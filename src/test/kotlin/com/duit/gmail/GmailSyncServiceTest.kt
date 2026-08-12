package com.duit.gmail

import com.duit.merchant.MerchantCategoryResolutionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Instant
import java.util.UUID

class GmailSyncServiceTest {
    private val repository = mockk<GmailRepository>()
    private val providerService = mockk<GmailMessageProviderService>()
    private val parsingService = mockk<EmailReceiptParsingService>()
    private val categoryResolutionService = mockk<MerchantCategoryResolutionService>()
    private val persistenceService = mockk<GmailExtractionPersistenceService>()
    private val deletionGuard = mockk<com.duit.privacy.DeletionGuard>() {
        every { ensureActive(any()) } returns Mono.empty()
    }
    private val service = GmailSyncService(
        repository,
        providerService,
        parsingService,
        categoryResolutionService,
        persistenceService,
        deletionGuard
    )

    @Test
    fun `duplicate Gmail message ID is not parsed or inserted again`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        val message = GmailMessage(
            "gmail-message-1",
            "receipt@example.com",
            "Receipt",
            Instant.now(),
            "transient body"
        )
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.just(message)
        every { repository.messageExists(userId, message.messageId) } returns Mono.just(true)

        StepVerifier.create(service.sync(userId))
            .expectNext(GmailSyncResponse(1, 0, 1, 0))
            .verifyComplete()

        verify(exactly = 0) { parsingService.parse(any()) }
        verify(exactly = 0) { repository.insertExtraction(any(), any(), any(), any(), any()) }
    }

    private fun connection(userId: UUID) = GmailConnection(
        UUID.randomUUID(),
        userId,
        "user@gmail.com",
        "encrypted",
        GMAIL_READONLY_SCOPE,
        GmailConnectionStatus.connected,
        Instant.now(),
        null
    )
}
