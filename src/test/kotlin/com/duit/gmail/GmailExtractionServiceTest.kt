package com.duit.gmail

import com.duit.transaction.TransactionResponse
import com.duit.transaction.TransactionService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class GmailExtractionServiceTest {
    private val repository = mockk<GmailRepository>()
    private val transactionService = mockk<TransactionService>()
    private val deletionGuard = mockk<com.duit.privacy.DeletionGuard>() {
        every { ensureActive(any()) } returns Mono.empty()
    }
    private val service = GmailExtractionService(repository, transactionService, deletionGuard)

    @Test
    fun `confirm creates categorisation and anomaly enabled imported transaction`() {
        val userId = UUID.randomUUID()
        val extraction = extraction(userId)
        val transactionId = UUID.randomUUID()
        every { repository.findExtractionForUpdate(userId, extraction.id) } returns Mono.just(extraction)
        coEvery {
            transactionService.createImportedTransaction(
                userId,
                extraction.amount,
                extraction.merchantName,
                extraction.suggestedCategoryId,
                "${extraction.sender}: ${extraction.subject}",
                extraction.occurredAt,
                "gmail",
                false,
                UserMerchantCategoryPreferenceSource.GMAIL_REVIEW
            )
        } returns transaction(transactionId, userId, extraction)
        every {
            repository.markConfirmed(userId, extraction.id, transactionId, extraction.occurredAt)
        } returns Mono.empty()

        StepVerifier.create(
            service.confirm(
                userId,
                extraction.id,
                ConfirmEmailExtractionRequest(extraction.suggestedCategoryId)
            )
        )
            .expectNextMatches {
                it.status == EmailExtractionStatus.confirmed && it.transactionId == transactionId
            }
            .verifyComplete()

        coVerify(exactly = 1) {
            transactionService.createImportedTransaction(
                userId,
                extraction.amount,
                extraction.merchantName,
                extraction.suggestedCategoryId,
                any(),
                extraction.occurredAt,
                "gmail",
                false,
                UserMerchantCategoryPreferenceSource.GMAIL_REVIEW
            )
        }
    }

    private fun extraction(userId: UUID) = EmailExtraction(
        id = UUID.randomUUID(),
        userId = userId,
        gmailMessageId = "message-id",
        sender = "Grab <no-reply@grab.com>",
        subject = "Your GrabFood e-receipt",
        receivedAt = Instant.parse("2026-07-08T11:30:00Z"),
        merchantName = "Village Park Restaurant",
        amount = BigDecimal("32.8000"),
        currency = "MYR",
        occurredAt = Instant.parse("2026-07-08T11:30:00Z"),
        suggestedCategoryId = UUID.randomUUID(),
        suggestedCategoryName = "Food & Dining",
        categorisationConfidence = "HIGH",
        status = EmailExtractionStatus.pending,
        transactionId = null,
        createdAt = Instant.now()
    )

    private fun transaction(
        id: UUID,
        userId: UUID,
        extraction: EmailExtraction
    ) = TransactionResponse(
        id = id,
        userId = userId,
        amount = extraction.amount.toPlainString(),
        currency = "MYR",
        amountMyr = extraction.amount.toPlainString(),
        fxRate = "1.000000",
        merchantId = UUID.randomUUID(),
        merchantName = extraction.merchantName,
        categoryId = extraction.suggestedCategoryId,
        categoryName = extraction.suggestedCategoryName,
        categoryIcon = null,
        categoryColor = null,
        description = extraction.subject,
        source = "gmail",
        occurredAt = extraction.occurredAt,
        createdAt = Instant.now()
    )
}
