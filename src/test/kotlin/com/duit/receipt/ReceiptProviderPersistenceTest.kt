package com.duit.receipt

import com.duit.privacy.grantedConsents
import com.duit.provider.*
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReceiptProviderPersistenceTest {
    @Test
    fun `OCR or AI failure cannot persist a pending extraction or write transactions`() {
        for (failOcr in listOf(true, false)) {
            val ocr = mockk<OcrService>()
            val ai = mockk<AiExtractionService>()
            val persistence = mockk<ReceiptPersistenceService>()
            val transactions = mockk<com.duit.transaction.TransactionService>()
            if (failOcr) coEvery { ocr.performOcr(any(),any()) } throws ProviderFailure()
            else {
                coEvery { ocr.performOcr(any(),any()) } returns OcrResult("Cafe Total 5",0.9,"fake")
                coEvery { ai.extract(any(),any()) } throws ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            val service = ReceiptService(ocr, ai, mockk(), persistence, mockk(), mockk(), mockk(), transactions, mockk(relaxed=true), grantedConsents())
            assertThrows(ProviderFailure::class.java) {
                runBlocking { service.processReceipt(java.util.UUID.randomUUID(), byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()), "image/jpeg") }
            }
            verify { listOf(persistence,transactions) wasNot Called }
        }
    }
}
