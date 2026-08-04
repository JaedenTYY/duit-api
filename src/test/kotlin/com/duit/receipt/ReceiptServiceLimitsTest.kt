package com.duit.receipt

import com.duit.anomaly.AnomalyDetectionService
import com.duit.category.CategoryRepository
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.merchant.MerchantService
import com.duit.transaction.TransactionRepository
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ReceiptServiceLimitsTest {
    private fun service(maxImageBytes: Int = 10 * 1024 * 1024) = ReceiptService(
        ocrService = OcrService(listOf(MockOcrProvider()), "mock"),
        aiExtractionService = AiExtractionService(listOf(MockAiExtractionProvider()), "mock", true),
        receiptExtractionRepository = mockk<ReceiptExtractionRepository>(),
        receiptItemRepository = mockk<ReceiptItemRepository>(),
        merchantService = mockk<MerchantService>(),
        transactionRepository = mockk<TransactionRepository>(),
        categoryRepository = mockk<CategoryRepository>(),
        objectMapper = jacksonObjectMapper(),
        categoryResolutionService = mockk<MerchantCategoryResolutionService>(),
        preferenceService = mockk<UserMerchantCategoryPreferenceService>(),
        anomalyDetectionService = mockk<AnomalyDetectionService>(),
        deletionGuard = mockk(relaxed = true),
        maxImageBytes = maxImageBytes
    )

    @Test
    fun `rejects receipt image larger than configured limit before provider calls`() {
        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                service(maxImageBytes = 4).processReceipt(
                    userId = UUID.randomUUID(),
                    imageBytes = ByteArray(5),
                    contentType = "image/jpeg"
                )
            }
        }

        assertEquals("Receipt image must not exceed 4 bytes", error.message)
    }

    @Test
    fun `rejects unsupported receipt image content type before provider calls`() {
        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                service().processReceipt(
                    userId = UUID.randomUUID(),
                    imageBytes = byteArrayOf(1),
                    contentType = "application/pdf"
                )
            }
        }

        assertEquals("Unsupported receipt image type 'application/pdf'. Use JPEG, PNG, or WebP.", error.message)
    }

    @Test
    fun `rejects invalid receipt image bytes before provider calls`() {
        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                service().processReceipt(
                    userId = UUID.randomUUID(),
                    imageBytes = byteArrayOf(1, 2, 3, 4),
                    contentType = "image/jpeg"
                )
            }
        }

        assertEquals("Receipt image data is invalid. Retake the photo or export it as JPEG, PNG, or WebP.", error.message)
    }
}
