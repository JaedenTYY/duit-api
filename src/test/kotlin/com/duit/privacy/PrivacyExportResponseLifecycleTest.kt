package com.duit.privacy

import com.duit.auth.RefreshCookieManager
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.ConsumedRateLimitPermit
import com.duit.ratelimit.LimitDenialKind
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitDeniedException
import com.duit.ratelimit.RateLimitIdentityHasher
import com.duit.ratelimit.RateLimitMetrics
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitPolicyProperties
import com.duit.ratelimit.RateLimitProperties
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import com.duit.ratelimit.TrackingRateLimitStore
import com.duit.ratelimit.testRateLimitKey
import com.duit.user.User
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.test.StepVerifier
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PrivacyExportResponseLifecycleTest {
    @Test
    fun `slow export response holds password archive user and global lifecycle leases`() {
        val now = Instant.parse("2026-08-04T00:00:00Z")
        val store = TrackingRateLimitStore(now)
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey("privacy-response"),
            policies = mapOf(
                RateLimitPolicyNames.PRIVACY_EXPORT_USER to RateLimitPolicyProperties(
                    capacity = 2,
                    refillTokens = 2,
                    refillPeriod = Duration.ofHours(1),
                    dailyQuota = 5,
                    concurrencyLimit = 1,
                    globalConcurrencyLimit = 1,
                    concurrencyLeaseDuration = Duration.ofMinutes(30)
                )
            )
        )
        val coordinator = RateLimitCoordinator(
            properties,
            RateLimitIdentityHasher(properties),
            store,
            RateLimitMetrics(SimpleMeterRegistry()),
            Clock.fixed(now, ZoneOffset.UTC)
        )
        val reauthentication = mockk<PrivacyReauthenticationService>()
        val exportService = mockk<PrivacyExportService>()
        val slowBody = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        every { reauthentication.requirePasswordReactive(any(), any()) } answers {
            assertThat(store.activeLeaseCount()).isEqualTo(2)
            Mono.just(mockk<User>())
        }
        every { exportService.create(any()) } answers {
            assertThat(store.activeLeaseCount()).isEqualTo(2)
            Mono.just(PrivacyExportArchive(Path.of("unused-test-archive.zip"), PrivacyExportService.DOWNLOAD_NAME))
        }
        every { exportService.streamAndDelete(any(), any()) } returns slowBody.asFlux()
        val controller = PrivacyController(
            exportService,
            reauthentication,
            mockk<AccountDeletionService>(),
            coordinator,
            mockk<ClientIpResolver>(),
            mockk<RefreshCookieManager>()
        )
        val firstUser = UUID.randomUUID()
        val secondUser = UUID.randomUUID()
        val firstResponse = controller.export(
            firstUser,
            PrivacyExportRequest("current-password"),
            exchangeWithPermit(coordinator, firstUser)
        ).block()!!
        val bodySubscription = firstResponse.body!!.subscribe()

        assertConcurrencyDenied(controller, coordinator, firstUser)
        assertConcurrencyDenied(controller, coordinator, secondUser)
        assertThat(store.activeLeaseCount()).isEqualTo(2)

        slowBody.tryEmitComplete()
        awaitNoActiveLeases(store)
        bodySubscription.dispose()
        verify(exactly = 1) { reauthentication.requirePasswordReactive(firstUser, "current-password") }
        verify(exactly = 1) { exportService.create(firstUser) }
    }

    private fun assertConcurrencyDenied(
        controller: PrivacyController,
        coordinator: RateLimitCoordinator,
        userId: UUID
    ) {
        StepVerifier.create(
            controller.export(
                userId,
                PrivacyExportRequest("current-password"),
                exchangeWithPermit(coordinator, userId)
            )
        ).expectErrorSatisfies { error ->
            assertThat(error).isInstanceOf(RateLimitDeniedException::class.java)
            assertThat((error as RateLimitDeniedException).kind)
                .isEqualTo(LimitDenialKind.CONCURRENCY)
        }.verify()
    }

    private fun exchangeWithPermit(
        coordinator: RateLimitCoordinator,
        userId: UUID
    ): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/privacy/export").build()
        )
        coordinator.recordConsumedPermit(
            exchange,
            ConsumedRateLimitPermit(
                RateLimitPolicyNames.PRIVACY_EXPORT_USER,
                RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
            )
        )
        return exchange
    }

    private fun awaitNoActiveLeases(store: TrackingRateLimitStore) {
        Flux.interval(Duration.ZERO, Duration.ofMillis(10))
            .filter { store.activeLeaseCount() == 0 }
            .next()
            .timeout(Duration.ofSeconds(2))
            .block()
    }
}
