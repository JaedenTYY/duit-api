package com.duit.ratelimit

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class RateLimitCoordinatorTest {
    private val now = Instant.parse("2026-07-28T10:00:00Z")
    private val store = mockk<RateLimitStore>()
    private val properties = properties()
    private val coordinator = RateLimitCoordinator(
        properties,
        RateLimitIdentityHasher(properties),
        store,
        RateLimitMetrics(SimpleMeterRegistry()),
        Clock.fixed(now, ZoneOffset.UTC)
    )
    private val subject = RateLimitSubject("user", "user-a")

    @Test
    fun `denied rate decision never invokes operation`() {
        every { store.consumeToken(any(), any()) } returns Mono.just(
            StoreRateDecision(false, 0, Duration.ofSeconds(12), now.plusSeconds(12))
        )
        var invoked = false

        StepVerifier.create(coordinator.protect("expensive", subject) {
            invoked = true
            Mono.just("result")
        })
            .expectErrorSatisfies { error ->
                assertThat(error).isInstanceOf(RateLimitDeniedException::class.java)
                assertThat((error as RateLimitDeniedException).kind).isEqualTo(LimitDenialKind.RATE)
            }
            .verify()

        assertThat(invoked).isFalse()
        verify(exactly = 0) { store.acquireLease(any(), any(), any(), any()) }
    }

    @Test
    fun `quota is consumed only after lease acquisition and provider start`() {
        allowRate()
        every { store.dailyQuota(any(), 3, any(), any(), false) } returns Mono.just(
            StoreQuotaDecision(true, 3, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(
            ConcurrencyDecision(true, 1, Duration.ZERO)
        )
        every { store.dailyQuota(any(), 3, any(), any(), true) } returns Mono.just(
            StoreQuotaDecision(true, 2, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.releaseLease(any(), any()) } returns Mono.just(true)

        StepVerifier.create(coordinator.protect("expensive", subject) { Mono.just("ok") })
            .expectNext("ok")
            .verifyComplete()

        verify(exactly = 1) { store.dailyQuota(any(), 3, any(), any(), false) }
        verify(exactly = 1) { store.dailyQuota(any(), 3, any(), any(), true) }
        verify(exactly = 1) { store.releaseLease(any(), any()) }
    }

    @Test
    fun `concurrency rejection does not consume daily quota`() {
        allowRate()
        every { store.dailyQuota(any(), 3, any(), any(), false) } returns Mono.just(
            StoreQuotaDecision(true, 3, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(
            ConcurrencyDecision(false, 1, Duration.ofSeconds(30))
        )

        StepVerifier.create(coordinator.protect("expensive", subject) { Mono.just("never") })
            .expectError(RateLimitDeniedException::class.java)
            .verify()

        verify(exactly = 0) { store.dailyQuota(any(), 3, any(), any(), true) }
    }

    @Test
    fun `cancellation and provider errors release owned lease`() {
        allowRate()
        every { store.dailyQuota(any(), 3, any(), any(), any()) } returns Mono.just(
            StoreQuotaDecision(true, 2, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(
            ConcurrencyDecision(true, 1, Duration.ZERO)
        )
        every { store.releaseLease(any(), any()) } returns Mono.just(true)

        val subscription = coordinator.protect("expensive", subject) { Mono.never<String>() }
            .subscribe()
        subscription.dispose()

        StepVerifier.create(
            coordinator.protect("expensive", subject) {
                Mono.error<String>(IllegalStateException("provider failed"))
            }
        ).expectError(IllegalStateException::class.java).verify()

        verify(exactly = 2) { store.releaseLease(any(), any()) }
    }

    @Test
    fun `fail closed outage is service unavailable while fail open read proceeds`() {
        every { store.consumeToken(any(), any()) } returns Mono.error(IllegalStateException("redis"))

        StepVerifier.create(coordinator.protect("expensive", subject) { Mono.just("never") })
            .expectError(RateLimitServiceUnavailableException::class.java)
            .verify()

        val failOpenProperties = properties(
            "read" to policy(
                dailyQuota = null,
                concurrencyLimit = null,
                failureMode = RateLimitFailureMode.FAIL_OPEN
            )
        )
        val failOpen = RateLimitCoordinator(
            failOpenProperties,
            RateLimitIdentityHasher(failOpenProperties),
            store,
            RateLimitMetrics(SimpleMeterRegistry()),
            Clock.fixed(now, ZoneOffset.UTC)
        )
        StepVerifier.create(failOpen.protect("read", subject) { Mono.just("allowed") })
            .expectNext("allowed")
            .verifyComplete()
    }

    private fun allowRate() {
        every { store.consumeToken(any(), any()) } returns Mono.just(
            StoreRateDecision(true, 4, Duration.ZERO, now.plusSeconds(60))
        )
    }

    private fun properties(
        vararg entries: Pair<String, RateLimitPolicyProperties>
    ): RateLimitProperties = RateLimitProperties(
        enabled = true,
        keySecret = testRateLimitKey(),
        policies = if (entries.isEmpty()) mapOf("expensive" to policy()) else mapOf(*entries)
    )

    private fun policy(
        dailyQuota: Long? = 3,
        concurrencyLimit: Int? = 1,
        failureMode: RateLimitFailureMode = RateLimitFailureMode.FAIL_CLOSED
    ) = RateLimitPolicyProperties(
        capacity = 5,
        refillTokens = 5,
        refillPeriod = Duration.ofMinutes(1),
        dailyQuota = dailyQuota,
        concurrencyLimit = concurrencyLimit,
        concurrencyLeaseDuration = Duration.ofSeconds(30),
        failureMode = failureMode
    )
}
