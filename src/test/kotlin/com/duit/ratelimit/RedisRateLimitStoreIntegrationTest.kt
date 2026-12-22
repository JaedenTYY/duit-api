package com.duit.ratelimit

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant

@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class RedisRateLimitStoreIntegrationTest {
    @Test
    fun `atomic token bucket enforces exact burst across concurrent callers`() {
        val policy = policy(capacity = 5, refillTokens = 5, refillPeriod = Duration.ofHours(1))
        val results = Flux.merge(
            (1..30).map { store.consumeToken("atomic-burst", policy) }
        ).collectList().block()!!
        assertThat(results.count { it.allowed }).isEqualTo(5)
        assertThat(results.count { !it.allowed }).isEqualTo(25)
        assertThat(results.filterNot { it.allowed }).allMatch { it.retryAfter > Duration.ZERO }
    }

    @Test
    fun `a refunded token can be used again, but never beyond capacity`() {
        val policy = policy(capacity = 1, refillTokens = 1, refillPeriod = Duration.ofHours(1))
        store.refundToken("refund", policy).block()
        assertThat(store.consumeToken("refund", policy).block()!!.allowed).isTrue()
        assertThat(store.consumeToken("refund", policy).block()!!.allowed).isFalse()
        store.refundToken("refund", policy).block()
        store.refundToken("refund", policy).block()
        assertThat(store.consumeToken("refund", policy).block()!!.allowed).isTrue()
        assertThat(store.consumeToken("refund", policy).block()!!.allowed).isFalse()
    }

    @Test
    fun `peeking reports what is left without using any`() {
        val policy = policy(capacity = 2, refillTokens = 2, refillPeriod = Duration.ofHours(1))
        repeat(5) { assertThat(store.peekToken("peek", policy).block()!!.remaining).isEqualTo(2) }
        assertThat(store.consumeToken("peek", policy).block()!!.remaining).isEqualTo(1)
        assertThat(store.peekToken("peek", policy).block()!!.remaining).isEqualTo(1)
        store.consumeToken("peek", policy).block()
        val empty = store.peekToken("peek", policy).block()!!
        assertThat(empty.allowed).isFalse()
        assertThat(empty.retryAfter).isBetween(Duration.ofMinutes(29), Duration.ofMinutes(30))
    }

    @Test
    fun `bucket refills and expired counter state recovers`() {
        val policy = policy(capacity = 1, refillTokens = 1, refillPeriod = Duration.ofMillis(150))
        assertThat(store.consumeToken("refill", policy).block()!!.allowed).isTrue()
        assertThat(store.consumeToken("refill", policy).block()!!.allowed).isFalse()
        val afterDelay = Mono.delay(Duration.ofMillis(200))
            .then(store.consumeToken("refill", policy))
            .block()!!
        assertThat(afterDelay.allowed).isTrue()
    }

    @Test
    fun `daily quota increments atomically and expires`() {
        val reset = Instant.now().plusSeconds(1)
        val results = Flux.merge(
            (1..10).map {
                store.dailyQuota(
                    "daily",
                    quota = 3,
                    ttl = Duration.ofMillis(250),
                    resetAt = reset,
                    consume = true
                )
            }
        ).collectList().block()!!
        assertThat(results.count { it.allowed }).isEqualTo(3)

        val recovered = Mono.delay(Duration.ofMillis(350))
            .then(
                store.dailyQuota(
                    "daily",
                    quota = 3,
                    ttl = Duration.ofSeconds(1),
                    resetAt = Instant.now().plusSeconds(1),
                    consume = true
                )
            ).block()!!
        assertThat(recovered.allowed).isTrue()
    }

    @Test
    fun `lease is shared owned and recovered by ttl`() {
        val first = store.acquireLease("lease", 1, Duration.ofMillis(250), "owner-a").block()!!
        val denied = store.acquireLease("lease", 1, Duration.ofMillis(250), "owner-b").block()!!
        assertThat(first.acquired).isTrue()
        assertThat(denied.acquired).isFalse()
        assertThat(store.releaseLease("lease", "forged-owner").block()).isFalse()
        assertThat(store.releaseLease("lease", "owner-a").block()).isTrue()
        assertThat(store.acquireLease("lease", 1, Duration.ofMillis(250), "owner-b").block()!!.acquired)
            .isTrue()
        val recovered = Mono.delay(Duration.ofMillis(300))
            .then(store.acquireLease("lease", 1, Duration.ofMillis(250), "owner-c"))
            .block()!!
        assertThat(recovered.acquired).isTrue()
    }

    @Test
    fun `independent guest IP bucket constrains concurrent token rotation`() {
        val ipPolicy = policy(3, 3, Duration.ofHours(1))
        val tokenPolicy = policy(60, 60, Duration.ofHours(1))
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey("guest-integration")
        )
        val hasher = RateLimitIdentityHasher(properties)
        val rawIp = "203.0.113.41"
        val ipKey = hasher.redisIdentity(
            RateLimitPolicyNames.GUEST_READ_IP,
            RateLimitSubject(RateLimitSubjectTypes.IP, rawIp)
        )

        val results = Flux.range(1, 20)
            .flatMap { index ->
                val rawToken = "rotating-token-$index"
                val tokenKey = hasher.redisIdentity(
                    RateLimitPolicyNames.GUEST_READ_TOKEN_IP,
                    RateLimitSubject(
                        RateLimitSubjectTypes.GUEST_TOKEN_AND_IP,
                        "$rawToken|$rawIp"
                    )
                )
                store.consumeToken(ipKey, ipPolicy)
                    .zipWith(store.consumeToken(tokenKey, tokenPolicy))
                    .map { it.t1.allowed && it.t2.allowed }
            }
            .collectList()
            .block()!!

        assertThat(results.count { it }).isEqualTo(3)
        val keys = template.keys("duit:rl:*").collectList().block()!!
        assertThat(keys).noneMatch { it.contains(rawIp) || it.contains("rotating-token") }
    }

    private fun policy(
        capacity: Long,
        refillTokens: Long,
        refillPeriod: Duration
    ) = RateLimitPolicyProperties(
        capacity = capacity,
        refillTokens = refillTokens,
        refillPeriod = refillPeriod
    )

    companion object {
        @Container
        @JvmStatic
        val redis = GenericContainer(DockerImageName.parse("redis:7.2-alpine"))
            .withExposedPorts(6379)

        private lateinit var factory: LettuceConnectionFactory
        private lateinit var template: ReactiveStringRedisTemplate
        private lateinit var store: RedisRateLimitStore

        @BeforeAll
        @JvmStatic
        fun setUp() {
            factory = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379))
            factory.afterPropertiesSet()
            val properties = RateLimitProperties(
                enabled = true,
                keySecret = testRateLimitKey(),
                redisTimeout = Duration.ofSeconds(2)
            )
            template = ReactiveStringRedisTemplate(factory)
            store = RedisRateLimitStore(
                template,
                properties,
                SimpleMeterRegistry()
            )
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            factory.destroy()
        }
    }
}
