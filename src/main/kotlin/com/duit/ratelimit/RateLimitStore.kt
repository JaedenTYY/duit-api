package com.duit.ratelimit

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

interface RateLimitStore {
    fun consumeToken(key: String, policy: RateLimitPolicyProperties): Mono<StoreRateDecision>

    /** What [consumeToken] would find now, without taking a token. */
    fun peekToken(key: String, policy: RateLimitPolicyProperties): Mono<StoreRateDecision>

    fun dailyQuota(
        key: String,
        quota: Long,
        ttl: Duration,
        resetAt: Instant,
        consume: Boolean
    ): Mono<StoreQuotaDecision>

    fun acquireLease(
        key: String,
        limit: Int,
        leaseDuration: Duration,
        ownerToken: String
    ): Mono<ConcurrencyDecision>

    fun releaseLease(key: String, ownerToken: String): Mono<Boolean>

    /** Puts back one token taken by [consumeToken], never above capacity. */
    fun refundToken(key: String, policy: RateLimitPolicyProperties): Mono<Void> = Mono.empty()
}

data class StoreRateDecision(
    val allowed: Boolean,
    val remaining: Long,
    val retryAfter: Duration,
    val resetAt: Instant
)

data class StoreQuotaDecision(
    val allowed: Boolean,
    val remaining: Long,
    val retryAfter: Duration,
    val resetAt: Instant
)

@Component
class RedisRateLimitStore(
    private val redisTemplate: ReactiveStringRedisTemplate,
    private val properties: RateLimitProperties,
    meterRegistry: MeterRegistry
) : RateLimitStore {
    private val timers = mutableMapOf<String, Timer>()
    private val timerRegistry = meterRegistry

    override fun consumeToken(
        key: String,
        policy: RateLimitPolicyProperties
    ): Mono<StoreRateDecision> = tokenBucket("token_bucket", key, policy, consume = true)

    override fun peekToken(key: String, policy: RateLimitPolicyProperties): Mono<StoreRateDecision> =
        tokenBucket("token_peek", key, policy, consume = false)

    private fun tokenBucket(
        operation: String,
        key: String,
        policy: RateLimitPolicyProperties,
        consume: Boolean
    ): Mono<StoreRateDecision> =
        timed(operation) {
            redisTemplate.execute(
                TOKEN_BUCKET_SCRIPT,
                listOf("$KEY_PREFIX$key:bucket"),
                listOf(
                    policy.capacity.toString(),
                    policy.refillTokens.toString(),
                    policy.refillPeriod.toMillis().toString(),
                    if (consume) "1" else "0"
                )
            )
                .single()
                .map(::parseRateDecision)
        }

    override fun refundToken(key: String, policy: RateLimitPolicyProperties): Mono<Void> =
        timed("token_refund") {
            redisTemplate.execute(REFUND_SCRIPT, listOf("$KEY_PREFIX$key:bucket"), listOf(policy.capacity.toString()))
                .then(Mono.just(true))
        }.then()

    override fun dailyQuota(
        key: String,
        quota: Long,
        ttl: Duration,
        resetAt: Instant,
        consume: Boolean
    ): Mono<StoreQuotaDecision> =
        timed(if (consume) "quota_consume" else "quota_check") {
            redisTemplate.execute(
                QUOTA_SCRIPT,
                listOf("$KEY_PREFIX$key:quota"),
                listOf(
                    quota.toString(),
                    ttl.toMillis().coerceAtLeast(1).toString(),
                    resetAt.epochSecond.toString(),
                    if (consume) "1" else "0"
                )
            )
                .single()
                .map(::parseQuotaDecision)
        }

    override fun acquireLease(
        key: String,
        limit: Int,
        leaseDuration: Duration,
        ownerToken: String
    ): Mono<ConcurrencyDecision> =
        timed("lease_acquire") {
            redisTemplate.execute(
                ACQUIRE_LEASE_SCRIPT,
                listOf("$KEY_PREFIX$key:leases"),
                listOf(limit.toString(), leaseDuration.toMillis().toString(), ownerToken)
            )
                .single()
                .map { raw ->
                    val values = split(raw, 3)
                    ConcurrencyDecision(
                        acquired = values[0] == "1",
                        activeLeases = values[1].toInt(),
                        retryAfter = Duration.ofMillis(values[2].toLong().coerceAtLeast(0))
                    )
                }
        }

    override fun releaseLease(key: String, ownerToken: String): Mono<Boolean> =
        timed("lease_release") {
            redisTemplate.execute(
                RELEASE_LEASE_SCRIPT,
                listOf("$KEY_PREFIX$key:leases"),
                listOf(ownerToken)
            )
                .single()
                .map { it == 1L }
        }

    private fun parseRateDecision(raw: String): StoreRateDecision {
        val values = split(raw, 4)
        return StoreRateDecision(
            allowed = values[0] == "1",
            remaining = values[1].toLong(),
            retryAfter = Duration.ofMillis(values[2].toLong().coerceAtLeast(0)),
            resetAt = Instant.ofEpochMilli(values[3].toLong())
        )
    }

    private fun parseQuotaDecision(raw: String): StoreQuotaDecision {
        val values = split(raw, 4)
        return StoreQuotaDecision(
            allowed = values[0] == "1",
            remaining = values[1].toLong(),
            retryAfter = Duration.ofSeconds(values[2].toLong().coerceAtLeast(0)),
            resetAt = Instant.ofEpochSecond(values[3].toLong())
        )
    }

    private fun split(raw: String, expected: Int): List<String> =
        raw.split(',').also {
            require(it.size == expected) { "Unexpected Redis limiter response" }
        }

    private fun <T : Any> timed(operation: String, supplier: () -> Mono<T>): Mono<T> =
        Mono.defer {
            val started = System.nanoTime()
            supplier()
                .timeout(properties.redisTimeout)
                .doFinally {
                    timer(operation).record(
                        System.nanoTime() - started,
                        TimeUnit.NANOSECONDS
                    )
                }
        }

    private fun timer(operation: String): Timer =
        synchronized(timers) {
            timers.getOrPut(operation) {
                Timer.builder("duit_rate_limit_redis_latency")
                    .tag("operation", operation)
                    .register(timerRegistry)
            }
        }

    companion object {
        private const val KEY_PREFIX = "duit:rl:"

        private val TOKEN_BUCKET_SCRIPT = DefaultRedisScript(
            """
            local nowParts = redis.call('TIME')
            local now = (tonumber(nowParts[1]) * 1000) + math.floor(tonumber(nowParts[2]) / 1000)
            local capacity = tonumber(ARGV[1])
            local refillTokens = tonumber(ARGV[2])
            local refillPeriod = tonumber(ARGV[3])
            local consume = ARGV[4] == '1'
            local values = redis.call('HMGET', KEYS[1], 'tokens', 'updated')
            local tokens = tonumber(values[1])
            local updated = tonumber(values[2])
            if tokens == nil or updated == nil then
                tokens = capacity
                updated = now
            end
            local elapsed = math.max(0, now - updated)
            tokens = math.min(capacity, tokens + (elapsed * refillTokens / refillPeriod))
            local allowed = 0
            if tokens >= 1 then
                allowed = 1
                if consume then tokens = tokens - 1 end
            end
            local retry = 0
            if allowed == 0 then
                retry = math.ceil(((1 - tokens) * refillPeriod) / refillTokens)
            end
            local reset = now + math.ceil(((capacity - tokens) * refillPeriod) / refillTokens)
            if consume then
                redis.call('HSET', KEYS[1], 'tokens', tokens, 'updated', now)
                local retention = math.max(refillPeriod, math.ceil((capacity * refillPeriod / refillTokens) * 2))
                redis.call('PEXPIRE', KEYS[1], retention)
            end
            return table.concat({allowed, math.floor(tokens), retry, reset}, ',')
            """.trimIndent(),
            String::class.java
        )

        private val REFUND_SCRIPT = DefaultRedisScript(
            """
            local tokens = tonumber(redis.call('HGET', KEYS[1], 'tokens'))
            if tokens ~= nil then
                redis.call('HSET', KEYS[1], 'tokens', math.min(tonumber(ARGV[1]), tokens + 1))
            end
            return 1
            """.trimIndent(),
            Long::class.java
        )

        private val QUOTA_SCRIPT = DefaultRedisScript(
            """
            local quota = tonumber(ARGV[1])
            local ttl = tonumber(ARGV[2])
            local resetAt = tonumber(ARGV[3])
            local consume = ARGV[4] == '1'
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count >= quota then
                return table.concat({0, 0, math.ceil(ttl / 1000), resetAt}, ',')
            end
            if consume then
                count = redis.call('INCR', KEYS[1])
                if count == 1 or redis.call('PTTL', KEYS[1]) < 0 then
                    redis.call('PEXPIRE', KEYS[1], ttl)
                end
            end
            return table.concat({1, math.max(0, quota - count), 0, resetAt}, ',')
            """.trimIndent(),
            String::class.java
        )

        private val ACQUIRE_LEASE_SCRIPT = DefaultRedisScript(
            """
            local nowParts = redis.call('TIME')
            local now = (tonumber(nowParts[1]) * 1000) + math.floor(tonumber(nowParts[2]) / 1000)
            local limit = tonumber(ARGV[1])
            local leaseMillis = tonumber(ARGV[2])
            local owner = ARGV[3]
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            local active = redis.call('ZCARD', KEYS[1])
            if active >= limit then
                local earliest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
                local retry = leaseMillis
                if earliest[2] ~= nil then
                    retry = math.max(1, tonumber(earliest[2]) - now)
                end
                return table.concat({0, active, retry}, ',')
            end
            redis.call('ZADD', KEYS[1], now + leaseMillis, owner)
            redis.call('PEXPIRE', KEYS[1], leaseMillis + 1000)
            return table.concat({1, active + 1, 0}, ',')
            """.trimIndent(),
            String::class.java
        )

        private val RELEASE_LEASE_SCRIPT = DefaultRedisScript(
            "return redis.call('ZREM', KEYS[1], ARGV[1])",
            Long::class.java
        )
    }
}
