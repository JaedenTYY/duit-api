package com.duit.gmail

import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.CategorisationResult
import com.duit.merchant.CategorisationSource
import com.duit.merchant.ConfidenceLevel
import com.duit.merchant.SemanticCallMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Instant
import java.util.UUID

class GmailSyncServiceTest {
    private val repository = mockk<GmailRepository>()
    private val providerService = mockk<GmailMessageProviderService> {
        every { providerName } returns "google"
    }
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

    @Test
    fun `new Gmail receipt is parsed categorised and persisted once`() {
        val userId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val connection = connection(userId)
        val message = GmailMessage(
            "gmail-message-2",
            "receipt@example.com",
            "Dinner receipt",
            Instant.parse("2026-08-11T04:00:00Z"),
            "merchant=Village Park amount=32.80"
        )
        val parsed = ParsedEmailReceipt(
            merchantName = "Village Park Restaurant",
            amount = BigDecimal("32.8000"),
            currency = "MYR",
            occurredAt = Instant.parse("2026-08-11T03:30:00Z")
        )
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.just(message)
        every { repository.messageExists(userId, message.messageId) } returns Mono.just(false)
        every { parsingService.parse(message) } returns Mono.just(parsed)
        coEvery {
            categoryResolutionService.resolveByMerchantName(
                userId,
                parsed.merchantName,
                SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
            )
        } returns CategorisationResult(
            merchantId = UUID.randomUUID(),
            merchantName = parsed.merchantName,
            categoryId = categoryId,
            source = CategorisationSource.SEMANTIC_SIMILARITY,
            personalised = false,
            similarityScore = 0.91,
            confidence = ConfidenceLevel.HIGH
        )
        every {
            persistenceService.persistIfConnected(
                userId,
                message,
                parsed,
                categoryId,
                ConfidenceLevel.HIGH.name
            )
        } returns Mono.just(true)

        StepVerifier.create(service.sync(userId))
            .expectNext(GmailSyncResponse(1, 1, 0, 0))
            .verifyComplete()

        verify(exactly = 1) { parsingService.parse(message) }
        verify(exactly = 1) {
            persistenceService.persistIfConnected(
                userId,
                message,
                parsed,
                categoryId,
                ConfidenceLevel.HIGH.name
            )
        }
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
