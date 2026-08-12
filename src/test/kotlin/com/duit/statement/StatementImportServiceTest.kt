package com.duit.statement

import com.duit.transaction.TransactionResponse
import com.duit.transaction.TransactionService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class StatementImportServiceTest {
    private val repository = mockk<StatementRepository>()
    private val transactionService = mockk<TransactionService>()
    private val deletionGuard = mockk<com.duit.privacy.DeletionGuard>() {
        every { ensureActive(any()) } returns Mono.empty()
    }
    private val service = StatementImportService(repository, transactionService, deletionGuard)

    @Test
    fun `confirm creates imported transactions and finalises selected rows`() {
        val userId = UUID.randomUUID()
        val uploadId = UUID.randomUUID()
        val selected = row(uploadId, "ZUS Coffee")
        val unselected = row(uploadId, "Grab")
        val transactionId = UUID.randomUUID()
        every { repository.findUploadForUpdate(userId, uploadId) } returns
            Mono.just(upload(userId, uploadId))
        every { repository.findRows(uploadId, lock = true) } returns Flux.just(selected, unselected)
        coEvery {
            transactionService.createImportedTransaction(
                userId,
                selected.amount,
                selected.merchantName,
                selected.suggestedCategoryId,
                selected.description,
                selected.occurredAt,
                "statement",
                false,
                UserMerchantCategoryPreferenceSource.STATEMENT_REVIEW
            )
        } returns transaction(transactionId, userId, selected)
        every {
            repository.markImported(selected.id, userId, transactionId, selected.occurredAt)
        } returns Mono.empty()
        every { repository.markRemainingSkipped(uploadId) } returns Mono.just(1)
        every { repository.confirmUpload(uploadId) } returns Mono.empty()

        StepVerifier.create(
            service.confirm(
                userId,
                uploadId,
                ConfirmStatementRequest(listOf(ConfirmStatementRow(selected.id, selected.suggestedCategoryId)))
            )
        )
            .expectNext(
                StatementImportResponse(
                    uploadId = uploadId,
                    importedCount = 1,
                    skippedCount = 1,
                    transactionIds = listOf(transactionId)
                )
            )
            .verifyComplete()

        coVerify(exactly = 1) {
            transactionService.createImportedTransaction(
                userId,
                selected.amount,
                selected.merchantName,
                selected.suggestedCategoryId,
                selected.description,
                selected.occurredAt,
                "statement",
                false,
                UserMerchantCategoryPreferenceSource.STATEMENT_REVIEW
            )
        }
    }

    @Test
    fun `credit selection fails atomically before any transaction is created`() {
        val userId = UUID.randomUUID()
        val uploadId = UUID.randomUUID()
        val debit = row(uploadId, "Cafe")
        val credit = row(uploadId, "Employer").copy(direction = StatementDirection.credit)
        every { repository.findUploadForUpdate(userId, uploadId) } returns Mono.just(upload(userId, uploadId))
        every { repository.findRows(uploadId, lock = true) } returns Flux.just(debit, credit)

        StepVerifier.create(
            service.confirm(
                userId,
                uploadId,
                ConfirmStatementRequest(
                    listOf(ConfirmStatementRow(debit.id), ConfirmStatementRow(credit.id))
                )
            )
        )
            .expectErrorSatisfies { error ->
                assertEquals(StatementValidationException::class.java, error.javaClass)
                assertEquals("Statement credits are not supported for expense import", error.message)
            }
            .verify()

        coVerify(exactly = 0) {
            transactionService.createImportedTransaction(
                any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    private fun upload(userId: UUID, uploadId: UUID) = StatementUpload(
        id = uploadId,
        userId = userId,
        fileName = "statement.pdf",
        fileHash = "a".repeat(64),
        status = StatementUploadStatus.pending,
        createdAt = Instant.parse("2026-07-09T00:00:00Z"),
        confirmedAt = null
    )

    private fun row(uploadId: UUID, merchant: String): StatementRow {
        val categoryId = UUID.randomUUID()
        return StatementRow(
            id = UUID.randomUUID(),
            uploadId = uploadId,
            userId = UUID.randomUUID(),
            sourceRowIndex = 0,
            rowHash = UUID.randomUUID().toString(),
            occurredAt = Instant.parse("2026-07-02T04:00:00Z"),
            description = "BANK ROW $merchant",
            merchantName = merchant,
            amount = BigDecimal("13.9000"),
            currency = "MYR",
            direction = StatementDirection.debit,
            suggestedCategoryId = categoryId,
            suggestedCategoryName = "Food & Dining",
            categorisationConfidence = "HIGH",
            status = StatementRowStatus.pending,
            transactionId = null,
            transactionOccurredAt = null
        )
    }

    private fun transaction(
        id: UUID,
        userId: UUID,
        row: StatementRow
    ) = TransactionResponse(
        id = id,
        userId = userId,
        amount = row.amount.toPlainString(),
        currency = row.currency,
        amountMyr = row.amount.toPlainString(),
        fxRate = "1.000000",
        merchantId = UUID.randomUUID(),
        merchantName = row.merchantName,
        categoryId = row.suggestedCategoryId,
        categoryName = row.suggestedCategoryName,
        categoryIcon = null,
        categoryColor = null,
        description = row.description,
        source = "statement",
        occurredAt = row.occurredAt,
        createdAt = Instant.now()
    )
}
