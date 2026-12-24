package com.duit.gmail

import com.duit.privacy.grantedConsents
import com.duit.privacy.DeletionGuard
import com.duit.privacy.PrivacyProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

class GmailPrivacyLifecycleTest {
    private val encryptedToken = "encrypted"
    private val plaintextToken = "provider-refresh-token"

    @Test
    fun `provider outcomes use a bounded low-cardinality metric`() {
        val registry = SimpleMeterRegistry()
        val service = revocationService(
            oauthResult = Mono.error(GmailProviderNon2xxException()),
            registry = registry
        )

        StepVerifier.create(service.revokeEncrypted(encryptedToken))
            .expectNext(GmailRevocationOutcome.PROVIDER_NON_2XX)
            .verifyComplete()

        assertEquals(
            1.0,
            registry.counter(
                "duit_gmail_revocation_total",
                "outcome",
                "provider_non_2xx"
            ).count()
        )
        assertEquals(1, registry.meters.size)
    }

    @Test
    fun `timeout transport category does not expose provider details`() {
        val service = revocationService(Mono.error(TimeoutException("token-bearing provider body")))

        StepVerifier.create(service.revokeEncrypted(encryptedToken))
            .expectNext(GmailRevocationOutcome.TIMEOUT)
            .verifyComplete()
    }

    @Test
    fun `cancellation is classified without swallowing programming defects`() {
        val cancelled = revocationService(Mono.error(CancellationException("cancelled")))
        StepVerifier.create(cancelled.revokeEncrypted(encryptedToken))
            .expectNext(GmailRevocationOutcome.CANCELLATION)
            .verifyComplete()

        val defect = revocationService(Mono.error(IllegalStateException("programming defect")))
        StepVerifier.create(defect.revokeEncrypted(encryptedToken))
            .expectError(IllegalStateException::class.java)
            .verify()
    }

    @Test
    fun `subscriber cancellation records the bounded cancellation outcome`() {
        val registry = SimpleMeterRegistry()
        val service = revocationService(Mono.never(), registry)

        StepVerifier.create(service.revokeEncrypted(encryptedToken))
            .thenCancel()
            .verify()

        assertEquals(
            1.0,
            registry.counter(
                "duit_gmail_revocation_total",
                "outcome",
                "cancellation"
            ).count()
        )
    }

    @Test
    fun `provider failure followed by local success returns generic disconnected result`() {
        val fixture = connectionService(GmailRevocationOutcome.PROVIDER_NON_2XX)

        StepVerifier.create(fixture.service.disconnect(fixture.userId, GmailDisconnectRequest(true)))
            .expectNext(GmailDisconnectResponse(disconnected = true))
            .verifyComplete()

        verify(exactly = 1) { fixture.repository.disconnect(fixture.userId) }
        verify(exactly = 1) { fixture.repository.deleteExtractions(fixture.userId) }
    }

    @Test
    fun `local persistence failure remains fatal after provider success or failure`() {
        listOf(GmailRevocationOutcome.SUCCESS, GmailRevocationOutcome.PROVIDER_NON_2XX).forEach { outcome ->
            val fixture = connectionService(outcome, localFailure = true)

            StepVerifier.create(fixture.service.disconnect(fixture.userId, GmailDisconnectRequest()))
                .expectError(GmailLocalPersistenceException::class.java)
                .verify()
        }
    }

    private fun revocationService(
        oauthResult: Mono<Void>,
        registry: SimpleMeterRegistry = SimpleMeterRegistry()
    ): GmailProviderRevocationService {
        val oauth = mockk<GoogleGmailOAuthClient>()
        val encryption = mockk<GmailTokenEncryptionService>()
        every { encryption.decrypt(encryptedToken) } returns plaintextToken
        every { oauth.revoke(plaintextToken) } returns oauthResult
        return GmailProviderRevocationService(
            oauth,
            encryption,
            PrivacyProperties(),
            GmailPrivacyMetrics(registry)
        )
    }

    private fun connectionService(
        revocationOutcome: GmailRevocationOutcome,
        localFailure: Boolean = false
    ): ConnectionFixture {
        val userId = UUID.randomUUID()
        val repository = mockk<GmailRepository>()
        val connection = GmailConnection(
                id = UUID.randomUUID(),
                userId = userId,
                providerEmail = "provider@example.test",
                encryptedRefreshToken = encryptedToken,
                scopes = GMAIL_READONLY_SCOPE,
                status = GmailConnectionStatus.connected,
                connectedAt = Instant.EPOCH,
                disconnectedAt = null
            )
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { repository.findConnectionForUpdate(userId) } returns Mono.just(connection)
        every { repository.disconnect(userId) } returns if (localFailure) {
            Mono.error(IllegalStateException("database unavailable"))
        } else {
            Mono.empty()
        }
        every { repository.deleteExtractions(userId) } returns Mono.just(2)
        every { repository.tombstoneExtractions(userId) } returns Mono.just(2)

        val providerService = mockk<GmailMessageProviderService>()
        every { providerService.providerName } returns "google"
        val revocation = mockk<GmailProviderRevocationService>()
        every { revocation.revokeEncrypted(encryptedToken) } returns Mono.just(revocationOutcome)
        val transaction = mockk<TransactionalOperator>()
        every { transaction.transactional(any<Mono<Void>>()) } answers { firstArg() }
        val guard = mockk<DeletionGuard>()
        every { guard.ensureActive(userId) } returns Mono.empty()

        return ConnectionFixture(
            userId,
            repository,
            GmailConnectionService(
                repository,
                providerService,
                mockk(),
                mockk(),
                mockk(),
                revocation,
                transaction,
                GmailPrivacyMetrics(SimpleMeterRegistry()),
                guard,
                grantedConsents()
            )
        )
    }

    private data class ConnectionFixture(
        val userId: UUID,
        val repository: GmailRepository,
        val service: GmailConnectionService
    )
}
