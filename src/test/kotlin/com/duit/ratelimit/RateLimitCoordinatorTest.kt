package com.duit.ratelimit

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.core.publisher.Flux
import reactor.core.publisher.Sinks
import reactor.test.StepVerifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class RateLimitCoordinatorTest {
    private val now = Instant.parse("2026-07-28T10:00:00Z")
    private val store = mockk<RateLimitStore>()
    private val properties = properties()
    private val meterRegistry = SimpleMeterRegistry()
    private val coordinator = RateLimitCoordinator(
        properties,
        RateLimitIdentityHasher(properties),
        store,
        RateLimitMetrics(meterRegistry),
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
    fun `the rate token is given back only for failures the caller chose, and the daily quota stays spent`() {
        allowRate()
        every { store.dailyQuota(any(), 3, any(), any(), any()) } returns Mono.just(
            StoreQuotaDecision(true, 2, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(ConcurrencyDecision(true, 1, Duration.ZERO))
        every { store.releaseLease(any(), any()) } returns Mono.just(true)
        every { store.refundToken(any(), any()) } returns Mono.empty()
        val refundOutage: (Throwable) -> Boolean = { it is IllegalStateException }

        StepVerifier.create(coordinator.protect("expensive", subject, refundOutage) { Mono.error<String>(IllegalStateException("down")) })
            .expectError(IllegalStateException::class.java)
            .verify()
        StepVerifier.create(coordinator.protect("expensive", subject, refundOutage) { Mono.error<String>(IllegalArgumentException("bad")) })
            .expectError(IllegalArgumentException::class.java)
            .verify()

        verify(exactly = 1) { store.refundToken(any(), any()) }
        verify(exactly = 2) { store.dailyQuota(any(), 3, any(), any(), true) }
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

    @Test
    fun `multiple checks consume every policy and use the longest denied retry`() {
        every { store.consumeToken(any(), any()) } returnsMany listOf(
            Mono.just(StoreRateDecision(false, 0, Duration.ofSeconds(4), now.plusSeconds(4))),
            Mono.just(StoreRateDecision(false, 0, Duration.ofSeconds(11), now.plusSeconds(11)))
        )

        StepVerifier.create(
            coordinator.checkAll(
                listOf(
                    RateLimitCheck("expensive", subject),
                    RateLimitCheck("expensive", subject.copy(canonicalValue = "user-b"))
                )
            )
        )
            .assertNext { decision ->
                assertThat(decision.allowed).isFalse()
                assertThat(decision.retryAfter).isEqualTo(Duration.ofSeconds(11))
                assertThat(decision.effectiveLimit).isEqualTo(Long.MAX_VALUE)
                assertThat(decision.remaining).isNull()
            }
            .verifyComplete()

        verify(exactly = 2) { store.consumeToken(any(), any()) }
    }

    @Test
    fun `consumed permit skips token bucket but retains quota and lease protection`() {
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

        StepVerifier.create(
            coordinator.protectAfterRateCheck(
                ConsumedRateLimitPermit("expensive", subject)
            ) { Mono.just("ok") }
        ).expectNext("ok").verifyComplete()

        verify(exactly = 0) { store.consumeToken(any(), any()) }
        verify(exactly = 1) { store.dailyQuota(any(), 3, any(), any(), false) }
        verify(exactly = 1) { store.acquireLease(any(), 1, any(), any()) }
        verify(exactly = 1) { store.dailyQuota(any(), 3, any(), any(), true) }
    }

    @Test
    fun `local active metric clears after success error cancellation and release failure`() {
        allowRate()
        every { store.dailyQuota(any(), 3, any(), any(), any()) } returns Mono.just(
            StoreQuotaDecision(true, 2, Duration.ZERO, now.plusSeconds(100))
        )
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(
            ConcurrencyDecision(true, 1, Duration.ZERO)
        )
        every { store.releaseLease(any(), any()) } returnsMany listOf(
            Mono.just(false),
            Mono.error(IllegalStateException("redis release failed")),
            Mono.just(true)
        )

        StepVerifier.create(coordinator.protect("expensive", subject) { Mono.just("ok") })
            .expectNext("ok")
            .verifyComplete()
        assertLocalActiveIsZero()

        StepVerifier.create(
            coordinator.protect("expensive", subject) {
                Mono.error<String>(IllegalStateException("provider failed"))
            }
        ).expectError(IllegalStateException::class.java).verify()
        assertLocalActiveIsZero()

        val subscription = coordinator.protect("expensive", subject) {
            Mono.never<String>()
        }.subscribe()
        subscription.dispose()
        assertLocalActiveIsZero()
        assertThat(meterRegistry.find("duit_concurrency_active").gauge()).isNull()
    }

    @Test
    fun `slow response body holds same user and global leases and releases after completion`() {
        val trackingStore = TrackingRateLimitStore(now)
        val lifecycleCoordinator = lifecycleCoordinator(trackingStore)
        val first = lifecycleCoordinator.beginAfterRateCheck(
            ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-a"))
        ).block()!!
        val slowBody = Sinks.many().unicast().onBackpressureBuffer<String>()
        val subscription = lifecycleCoordinator.protectResponseBody(first) { slowBody.asFlux() }.subscribe()

        StepVerifier.create(
            lifecycleCoordinator.beginAfterRateCheck(
                ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-a"))
            )
        ).expectErrorSatisfies { error ->
            assertThat(error).isInstanceOf(RateLimitDeniedException::class.java)
            assertThat((error as RateLimitDeniedException).kind).isEqualTo(LimitDenialKind.CONCURRENCY)
        }.verify()

        StepVerifier.create(
            lifecycleCoordinator.beginAfterRateCheck(
                ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-b"))
            )
        ).expectErrorSatisfies { error ->
            assertThat(error).isInstanceOf(RateLimitDeniedException::class.java)
            assertThat((error as RateLimitDeniedException).kind).isEqualTo(LimitDenialKind.CONCURRENCY)
        }.verify()

        assertThat(trackingStore.activeLeaseCount()).isEqualTo(2)
        slowBody.tryEmitComplete()
        awaitNoActiveLeases(trackingStore)
        subscription.dispose()

        val afterCompletion = lifecycleCoordinator.beginAfterRateCheck(
            ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-b"))
        ).block()!!
        lifecycleCoordinator.completeProtectedOperation(afterCompletion).block()
        assertThat(trackingStore.activeLeaseCount()).isZero()
    }

    @Test
    fun `response cancellation releases user and global leases`() {
        val trackingStore = TrackingRateLimitStore(now)
        val lifecycleCoordinator = lifecycleCoordinator(trackingStore)
        val protected = lifecycleCoordinator.beginAfterRateCheck(
            ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-a"))
        ).block()!!

        val subscription = lifecycleCoordinator.protectResponseBody(protected) {
            Flux.never<String>()
        }.subscribe()
        subscription.dispose()

        awaitNoActiveLeases(trackingStore)
    }

    @Test
    fun `response streaming failure releases user and global leases`() {
        val trackingStore = TrackingRateLimitStore(now)
        val lifecycleCoordinator = lifecycleCoordinator(trackingStore)
        val protected = lifecycleCoordinator.beginAfterRateCheck(
            ConsumedRateLimitPermit("export", RateLimitSubject(RateLimitSubjectTypes.USER, "user-a"))
        ).block()!!

        StepVerifier.create(
            lifecycleCoordinator.protectResponseBody(protected) {
                Flux.error<String>(IllegalStateException("stream failed"))
            }
        ).expectError(IllegalStateException::class.java).verify()

        assertThat(trackingStore.activeLeaseCount()).isZero()
    }

    private fun assertLocalActiveIsZero() {
        assertThat(
            meterRegistry.get("duit_concurrency_active_local")
                .tag("policy", "expensive")
                .gauge()
                .value()
        ).isZero()
    }

    private fun lifecycleCoordinator(store: RateLimitStore): RateLimitCoordinator {
        val lifecycleProperties = properties(
            "export" to policy(
                dailyQuota = null,
                concurrencyLimit = 1,
                globalConcurrencyLimit = 1
            )
        )
        return RateLimitCoordinator(
            lifecycleProperties,
            RateLimitIdentityHasher(lifecycleProperties),
            store,
            RateLimitMetrics(SimpleMeterRegistry()),
            Clock.fixed(now, ZoneOffset.UTC)
        )
    }

    @Test
    fun `allowance reads both limits without using either`() {
        every { store.peekToken(any(), any()) } returns Mono.just(
            StoreRateDecision(false, 0, Duration.ofMinutes(9), now.plusSeconds(3600))
        )
        every { store.dailyQuota(any(), 3, any(), any(), false) } returns Mono.just(
            StoreQuotaDecision(true, 2, Duration.ZERO, now.plusSeconds(100))
        )

        val left = coordinator.allowance("expensive", subject).block()!!

        assertThat(left.dayLimit).isEqualTo(3)
        assertThat(left.dayLeft).isEqualTo(2)
        assertThat(left.dayResetsAt).isAfter(now).isBeforeOrEqualTo(now.plus(Duration.ofDays(1)))
        assertThat(left.nextAt).isEqualTo(now.plus(Duration.ofMinutes(9)))
        verify(exactly = 0) { store.consumeToken(any(), any()) }
        verify(exactly = 0) { store.dailyQuota(any(), any(), any(), any(), true) }
    }

    private fun awaitNoActiveLeases(store: TrackingRateLimitStore) {
        Flux.interval(Duration.ZERO, Duration.ofMillis(10))
            .filter { store.activeLeaseCount() == 0 }
            .next()
            .timeout(Duration.ofSeconds(2))
            .block()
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
        globalConcurrencyLimit: Int? = null,
        failureMode: RateLimitFailureMode = RateLimitFailureMode.FAIL_CLOSED
    ) = RateLimitPolicyProperties(
        capacity = 5,
        refillTokens = 5,
        refillPeriod = Duration.ofMinutes(1),
        dailyQuota = dailyQuota,
        concurrencyLimit = concurrencyLimit,
        globalConcurrencyLimit = globalConcurrencyLimit,
        concurrencyLeaseDuration = Duration.ofSeconds(30),
        failureMode = failureMode
    )

}
