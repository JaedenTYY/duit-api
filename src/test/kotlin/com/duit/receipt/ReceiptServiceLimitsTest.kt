package com.duit.receipt

import com.duit.privacy.grantedConsents
import com.duit.category.CategoryService
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.transaction.TransactionService
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ReceiptServiceLimitsTest {
    private fun service(maxImageBytes: Int = 10 * 1024 * 1024) = ReceiptService(
        ocrService = OcrService(listOf(MockOcrProvider()), "mock"),
        aiExtractionService = AiExtractionService(listOf(MockAiExtractionProvider()), "mock"),
        receiptExtractionRepository = mockk<ReceiptExtractionRepository>(),
        receiptPersistenceService = mockk(),
        receiptIntegrityRepository = mockk(),
        categoryService = mockk<CategoryService>(),
        categoryResolutionService = mockk<MerchantCategoryResolutionService>(),
        transactionService = mockk<TransactionService>(),
        deletionGuard = mockk(relaxed = true),
        consents = grantedConsents(),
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
