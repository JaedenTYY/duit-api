package com.duit.ratelimit

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class TokenBucketBehaviorTest {
    @Test
    fun `burst exhaustion and refill boundaries follow injected clock`() {
        val clock = MutableClock(Instant.parse("2026-07-28T00:00:00Z"))
        val policy = RateLimitPolicyProperties(
            capacity = 2,
            refillTokens = 1,
            refillPeriod = Duration.ofSeconds(10)
        )
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey(),
            policies = mapOf("test" to policy)
        )
        val coordinator = RateLimitCoordinator(
            properties,
            RateLimitIdentityHasher(properties),
            InMemoryTokenBucketStore(clock),
            RateLimitMetrics(SimpleMeterRegistry()),
            clock
        )
        val subject = RateLimitSubject("user", "one")

        assertThat(coordinator.check("test", subject).block()!!.allowed).isTrue()
        assertThat(coordinator.check("test", subject).block()!!.allowed).isTrue()
        val exhausted = coordinator.check("test", subject).block()!!
        assertThat(exhausted.allowed).isFalse()
        assertThat(exhausted.remaining).isZero()
        assertThat(exhausted.retryAfter).isEqualTo(Duration.ofSeconds(10))

        clock.advance(Duration.ofSeconds(5))
        assertThat(coordinator.check("test", subject).block()!!.retryAfter)
            .isEqualTo(Duration.ofSeconds(5))
        clock.advance(Duration.ofSeconds(5))
        assertThat(coordinator.check("test", subject).block()!!.allowed).isTrue()
    }
}

private class InMemoryTokenBucketStore(
    private val clock: Clock
) : RateLimitStore {
    private val states = mutableMapOf<String, State>()

    override fun peekToken(key: String, policy: RateLimitPolicyProperties): Mono<StoreRateDecision> =
        Mono.error(UnsupportedOperationException())

    override fun consumeToken(
        key: String,
        policy: RateLimitPolicyProperties
    ): Mono<StoreRateDecision> = Mono.fromSupplier {
        synchronized(states) {
            val now = clock.instant()
            val current = states[key] ?: State(policy.capacity.toDouble(), now)
            val elapsedMillis = Duration.between(current.updatedAt, now).toMillis().coerceAtLeast(0)
            val refilled = (
                current.tokens +
                    elapsedMillis * policy.refillTokens.toDouble() / policy.refillPeriod.toMillis()
                ).coerceAtMost(policy.capacity.toDouble())
            val allowed = refilled >= 1.0
            val remainingTokens = if (allowed) refilled - 1.0 else refilled
            states[key] = State(remainingTokens, now)
            val missingForNext = (1.0 - remainingTokens).coerceAtLeast(0.0)
            val retryMillis = if (allowed) 0 else kotlin.math.ceil(
                missingForNext * policy.refillPeriod.toMillis() / policy.refillTokens
            ).toLong()
            val resetMillis = kotlin.math.ceil(
                (policy.capacity - remainingTokens) *
                    policy.refillPeriod.toMillis() / policy.refillTokens
            ).toLong()
            StoreRateDecision(
                allowed,
                remainingTokens.toLong(),
                Duration.ofMillis(retryMillis),
                now.plusMillis(resetMillis)
            )
        }
    }

    override fun dailyQuota(
        key: String,
        quota: Long,
        ttl: Duration,
        resetAt: Instant,
        consume: Boolean
    ): Mono<StoreQuotaDecision> = Mono.error(UnsupportedOperationException())

    override fun acquireLease(
        key: String,
        limit: Int,
        leaseDuration: Duration,
        ownerToken: String
    ): Mono<ConcurrencyDecision> = Mono.error(UnsupportedOperationException())

    override fun releaseLease(key: String, ownerToken: String): Mono<Boolean> =
        Mono.error(UnsupportedOperationException())

    private data class State(val tokens: Double, val updatedAt: Instant)
}

private class MutableClock(
    private var current: Instant
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = current
    fun advance(duration: Duration) {
        current = current.plus(duration)
    }
}
