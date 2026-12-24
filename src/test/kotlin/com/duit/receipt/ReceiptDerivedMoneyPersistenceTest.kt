package com.duit.receipt

import com.duit.privacy.grantedConsents
import com.duit.financial.FinancialValidationException
import com.duit.transaction.TransactionService
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class ReceiptDerivedMoneyPersistenceTest {
    @Test
    fun `derived line overflow leaves extraction and item persistence untouched`() {
        val extractionRepository = mockk<ReceiptExtractionRepository>(relaxed = true)
        val itemRepository = mockk<ReceiptItemRepository>(relaxed = true)
        val aiExtractionService = AiExtractionService(
            providers = listOf(object : AiExtractionProvider {
                override val name = "overflow"

                override suspend fun extract(ocrText: String, ocrConfidence: Double) = ExtractedReceiptData(
                    merchantName = "Overflow Merchant",
                    merchantCategoryHint = null,
                    date = null,
                    currency = "MYR",
                    lineItems = listOf(
                        LineItem("Item", BigDecimal("10000000.0000"), BigDecimal("10.0000"))
                    ),
                    subtotal = BigDecimal("99999999.9999"),
                    tax = null,
                    total = BigDecimal("99999999.9999"),
                    paymentMethod = "unknown",
                    confidence = "high"
                )
            }),
            configuredProvider = "overflow",
        )
        val ocrService = OcrService(
            providers = listOf(object : OcrProvider {
                override val name = "fixed"

                override suspend fun performOcr(imageBytes: ByteArray, contentType: String) = OcrResult(
                    text = "receipt",
                    confidence = 0.99,
                    provider = name
                )
            }),
            configuredProvider = "fixed"
        )
        val service = ReceiptService(
            ocrService = ocrService,
            aiExtractionService = aiExtractionService,
            receiptExtractionRepository = extractionRepository,
            receiptPersistenceService = ReceiptPersistenceService(
                extractionRepository,
                itemRepository,
                jacksonObjectMapper()
            ),
            receiptIntegrityRepository = mockk(),
            categoryService = mockk(),
            categoryResolutionService = mockk(),
            transactionService = mockk(),
            deletionGuard = mockk(relaxed = true),
            consents = grantedConsents()
        )

        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                service.processReceipt(
                    UUID.randomUUID(),
                    byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
                    MediaType.IMAGE_JPEG_VALUE
                )
            }
        }

        assertEquals("Receipt financial values require review before confirmation", error.safePublicMessage)
        coVerify(exactly = 0) { extractionRepository.save(any()) }
        verify(exactly = 0) { itemRepository.saveAll(any<Iterable<ReceiptItem>>()) }
    }

    @Test
    fun `receipt confirmation rejects derived MYR overflow before transaction persistence`() {
        val userId = UUID.randomUUID()
        val extractionId = UUID.randomUUID()
        val extractionRepository = mockk<ReceiptExtractionRepository>()
        val transactionService = mockk<TransactionService>()
        coEvery { extractionRepository.findByIdAndUserIdForUpdate(extractionId, userId) } returns ReceiptExtraction(
            id = extractionId,
            userId = userId,
            rawOcrText = "",
            extractedData = io.r2dbc.postgresql.codec.Json.of("{}"),
            confidence = "high",
            status = "pending"
        )
        coEvery {
            transactionService.createReceiptTransaction(
                userId = userId,
                amount = "50000000.0000",
                currency = "SGD",
                merchantName = null,
                categoryId = null,
                description = null,
                occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                fxRate = "2.000000",
                rememberMerchantCategory = false
            )
        } throws FinancialValidationException("amountMyr", "Derived MYR amount exceeds supported maximum")
        val service = ReceiptService(
            ocrService = mockk(),
            aiExtractionService = mockk(),
            receiptExtractionRepository = extractionRepository,
            receiptPersistenceService = mockk(),
            receiptIntegrityRepository = mockk(),
            categoryService = mockk(),
            categoryResolutionService = mockk(),
            transactionService = transactionService,
            deletionGuard = mockk(relaxed = true),
            consents = grantedConsents()
        )

        val error = assertThrows(FinancialValidationException::class.java) {
            runBlocking {
                service.confirmExtraction(
                    userId,
                    ConfirmExtractionRequest(
                        extractionId = extractionId,
                        amount = "50000000.0000",
                        currency = "SGD",
                        categoryId = null,
                        description = null,
                        occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                        fxRate = "2.000000",
                        merchantName = null
                    )
                )
            }
        }

        assertEquals("amountMyr", error.field)
        coVerify(exactly = 1) {
            transactionService.createReceiptTransaction(
                userId = userId,
                amount = "50000000.0000",
                currency = "SGD",
                merchantName = null,
                categoryId = null,
                description = null,
                occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                fxRate = "2.000000",
                rememberMerchantCategory = false
            )
        }
        coVerify(exactly = 0) { extractionRepository.save(any()) }
    }
}
