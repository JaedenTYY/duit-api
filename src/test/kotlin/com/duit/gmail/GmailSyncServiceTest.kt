package com.duit.gmail

import com.duit.privacy.grantedConsents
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
        deletionGuard,
        grantedConsents()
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

    @Test
    fun `an access Google has ended is forgotten, but only that token`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.error(GmailReconnectException())
        every { repository.forgetEndedToken(userId, connection.encryptedRefreshToken!!) } returns Mono.just(1L)

        StepVerifier.create(service.sync(userId)).verifyError(GmailReconnectException::class.java)

        verify(exactly = 1) { repository.forgetEndedToken(userId, connection.encryptedRefreshToken!!) }
    }

    @Test
    fun `a server problem keeps the Gmail connection`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.error(GmailConnectionException("wrong secret"))

        StepVerifier.create(service.sync(userId)).verifyError(GmailConnectionException::class.java)

        verify(exactly = 0) { repository.forgetEndedToken(any(), any()) }
    }

    @Test
    fun `unreadable email is ignored but the rest of the sync continues`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        val bad = GmailMessage("gmail-bad", "news@example.com", "Newsletter", Instant.now(), "not a receipt")
        val ok = GmailMessage("gmail-ok", "receipt@example.com", "Receipt", Instant.now(), "receipt")
        val parsed = ParsedEmailReceipt("Kedai", BigDecimal("5.0000"), "MYR", Instant.now())
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.just(bad, ok)
        every { repository.messageExists(userId, any()) } returns Mono.just(false)
        every { parsingService.parse(bad) } returns
            Mono.error(com.duit.provider.ProviderFailure(com.duit.provider.ProviderFailureReason.INVALID_RESPONSE))
        every { parsingService.parse(ok) } returns Mono.just(parsed)
        coEvery { categoryResolutionService.resolveByMerchantName(userId, "Kedai", any()) } returns CategorisationResult(
            merchantId = UUID.randomUUID(), merchantName = "Kedai", categoryId = null,
            source = CategorisationSource.NONE, personalised = false
        )
        every { persistenceService.persistIfConnected(userId, ok, parsed, null, null) } returns Mono.just(true)

        StepVerifier.create(service.sync(userId))
            .expectNext(GmailSyncResponse(2, 1, 0, 1))
            .verifyComplete()
    }

    @Test
    fun `provider outage still fails the sync`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        val message = GmailMessage("gmail-down", "receipt@example.com", "Receipt", Instant.now(), "receipt")
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.just(message)
        every { repository.messageExists(userId, any()) } returns Mono.just(false)
        every { parsingService.parse(message) } returns Mono.error(com.duit.provider.ProviderFailure())

        StepVerifier.create(service.sync(userId))
            .expectError(com.duit.provider.ProviderFailure::class.java)
            .verify()
    }

    @Test
    fun `an email the reader cannot make sense of is skipped, but a provider outage stops the check`() {
        val userId = UUID.randomUUID()
        val connection = connection(userId)
        val unreadable = GmailMessage("gmail-message-3", "a@example.com", "Odd", Instant.now(), "body")
        val next = GmailMessage("gmail-message-4", "b@example.com", "Receipt", Instant.now(), "body")
        every { repository.findConnection(userId) } returns Mono.just(connection)
        every { providerService.messages(connection) } returns Flux.just(unreadable, next)
        every { repository.messageExists(userId, any()) } returns Mono.just(false)
        every { parsingService.parse(unreadable) } returns
            Mono.error(com.duit.provider.ProviderFailure(com.duit.provider.ProviderFailureReason.INVALID_RESPONSE))
        every { parsingService.parse(next) } returns
            Mono.error(com.duit.provider.ProviderFailure(com.duit.provider.ProviderFailureReason.UNAVAILABLE, 429))

        StepVerifier.create(service.sync(userId))
            .expectErrorMatches { it is com.duit.provider.ProviderFailure && it.status == 429 }
            .verify()
        // The unreadable one did not stop the check: the next email was still tried.
        verify(exactly = 1) { parsingService.parse(next) }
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
