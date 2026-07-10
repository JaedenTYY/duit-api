package com.duit.receipt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class AiExtractionServiceTest {
    private val mockProvider = MockAiExtractionProvider()
    private val qwenProvider = StaticProvider("qwen")
    private val claudeProvider = StaticProvider("claude")
    private val geminiProvider = StaticProvider("gemini")

    @Test
    fun `APP_MOCK_AI forces mock provider`() = runBlocking {
        val service = AiExtractionService(
            providers = listOf(mockProvider, qwenProvider, claudeProvider, geminiProvider),
            configuredProvider = "qwen",
            mockAi = true
        )

        val data = service.extract("ignored", 0.99)

        assertEquals("mock", service.selectedProviderName())
        assertEquals("Drip & Brew Cafe", data.merchantName)
    }

    @Test
    fun `selects configured provider when mock is disabled`() = runBlocking {
        val service = AiExtractionService(
            providers = listOf(mockProvider, qwenProvider, claudeProvider, geminiProvider),
            configuredProvider = "qwen",
            mockAi = false
        )

        val data = service.extract("receipt text", 0.8)

        assertEquals("qwen", service.selectedProviderName())
        assertEquals("qwen merchant", data.merchantName)
    }

    @Test
    fun `selects gemini provider when configured`() = runBlocking {
        val service = AiExtractionService(
            providers = listOf(mockProvider, qwenProvider, claudeProvider, geminiProvider),
            configuredProvider = "gemini",
            mockAi = false
        )

        val data = service.extract("receipt text", 0.8)

        assertEquals("gemini", service.selectedProviderName())
        assertEquals("gemini merchant", data.merchantName)
    }

    @Test
    fun `unsupported provider fails with controlled error`() {
        val service = AiExtractionService(
            providers = listOf(mockProvider, qwenProvider, claudeProvider, geminiProvider),
            configuredProvider = "unknown",
            mockAi = false
        )

        assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { service.extract("receipt text", 0.8) }
        }
    }

    private class StaticProvider(override val name: String) : AiExtractionProvider {
        override suspend fun extract(ocrText: String, ocrConfidence: Double) = ExtractedReceiptData(
            merchantName = "$name merchant",
            merchantCategoryHint = null,
            date = null,
            currency = "MYR",
            lineItems = listOf(LineItem("Item", BigDecimal.ONE, BigDecimal("1.00"))),
            subtotal = BigDecimal("1.00"),
            tax = null,
            total = BigDecimal("1.00"),
            paymentMethod = "unknown",
            confidence = "high"
        )
    }
}
