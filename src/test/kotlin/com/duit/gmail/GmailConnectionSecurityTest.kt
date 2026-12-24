package com.duit.gmail

import com.duit.privacy.grantedConsents
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import org.springframework.transaction.reactive.TransactionalOperator
import java.time.Instant
import java.util.Base64
import java.util.UUID

class GmailConnectionSecurityTest {
    @Test
    fun `refresh token encryption round trips without exposing plaintext`() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val service = GmailTokenEncryptionService(key)

        val encrypted = service.encrypt("refresh-token-secret")

        assertFalse(encrypted.contains("refresh-token-secret"))
        assertEquals("refresh-token-secret", service.decrypt(encrypted))
    }

    @Test
    fun `authorization URL requests only Gmail read only scope`() {
        val client = GoogleGmailOAuthClient(
            "client-id",
            "client-secret",
            "http://localhost:8080/gmail/callback"
        )

        val url = client.authorizationUrl("state")

        assertTrue(url.contains("gmail.readonly"))
        assertFalse(url.contains("gmail.modify"))
        assertFalse(url.contains("mail.google.com"))
    }

    @Test
    fun `mock disconnect clears local connection without Google revoke`() {
        val userId = UUID.randomUUID()
        val repository = mockk<GmailRepository>()
        val providerService = mockk<GmailMessageProviderService>()
        val oauthClient = mockk<GoogleGmailOAuthClient>()
        every { providerService.providerName } returns "mock"
        val connection = GmailConnection(
                UUID.randomUUID(),
                userId,
                "mock@gmail.com",
                null,
                GMAIL_READONLY_SCOPE,
                GmailConnectionStatus.connected,
                Instant.now(),
                null
            )
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { repository.findConnectionForUpdate(userId) } returns Mono.just(connection)
        every { repository.disconnect(userId) } returns Mono.empty()
        val revocationService = mockk<GmailProviderRevocationService>()
        val transactionalOperator = mockk<TransactionalOperator>()
        val deletionGuard = mockk<com.duit.privacy.DeletionGuard>()
        every { deletionGuard.ensureActive(userId) } returns Mono.empty()
        every { transactionalOperator.transactional(any<Mono<Void>>()) } answers { firstArg() }
        val service = GmailConnectionService(
            repository,
            providerService,
            mockk(),
            oauthClient,
            mockk(),
            revocationService,
            transactionalOperator,
            mockk(relaxed = true),
            deletionGuard,
            grantedConsents()
        )

        StepVerifier.create(service.disconnect(userId, GmailDisconnectRequest()))
            .expectNext(GmailDisconnectResponse(disconnected = true))
            .verifyComplete()

        verify(exactly = 1) { repository.disconnect(userId) }
        verify(exactly = 0) { oauthClient.revoke(any()) }
    }
}
