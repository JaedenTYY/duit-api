package com.duit.receipt

import com.duit.financial.FinancialValidationException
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

    @Test
    fun `missing or zero total cannot become an authoritative receipt value`() {
        val service = serviceFor(
            receipt(total = BigDecimal.ZERO, fieldsNeedingReview = listOf("total_amount"))
        )

        assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { service.extract("receipt", 0.8) }
        }
    }

    @Test
    fun `excess precision and invalid quantity fail controlled normalization`() {
        assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { serviceFor(receipt(total = BigDecimal("1.00000"))).extract("receipt", 0.8) }
        }
        assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                serviceFor(receipt(lineItems = listOf(LineItem("Item", BigDecimal.ZERO, BigDecimal.ONE))))
                    .extract("receipt", 0.8)
            }
        }
    }

    @Test
    fun `user-visible extracted total remains authoritative while reconciliation is flagged`() = runBlocking {
        val data = serviceFor(
            receipt(
                subtotal = BigDecimal("10.0000"),
                tax = BigDecimal("1.0000"),
                total = BigDecimal("10.0000")
            )
        ).extract("receipt", 0.8)

        assertEquals(BigDecimal("10.0000"), data.total)
        assertEquals(true, "total_amount" in data.fieldsNeedingReview)
    }

    @Test
    fun `line totals use one checked HALF_UP derived-money boundary`() = runBlocking {
        val data = serviceFor(
            receipt(
                lineItems = listOf(
                    LineItem("Item", BigDecimal("1.0001"), BigDecimal("1.0001"))
                )
            )
        ).extract("receipt", 0.8)

        assertEquals("1.0002", data.toResponse().lineItems.single().lineTotal)
    }

    @Test
    fun `unrepresentable extracted line total fails with controlled review semantics`() {
        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking {
                serviceFor(
                    receipt(
                        lineItems = listOf(
                            LineItem("Item", BigDecimal("10000000.0000"), BigDecimal("10.0000"))
                        )
                    )
                ).extract("receipt", 0.8)
            }
        }

        assertEquals("Receipt financial values require review before confirmation", error.safePublicMessage)
    }

    @Test
    fun `receipt response cannot serialize an unrepresentable derived line total`() {
        assertThrows(FinancialValidationException::class.java) {
            receipt(
                lineItems = listOf(
                    LineItem("Item", BigDecimal("10000000.0000"), BigDecimal("10.0000"))
                )
            ).toResponse()
        }
    }

    private fun serviceFor(data: ExtractedReceiptData) = AiExtractionService(
        providers = listOf(object : AiExtractionProvider {
            override val name = "fixed"
            override suspend fun extract(ocrText: String, ocrConfidence: Double) = data
        }),
        configuredProvider = "fixed",
        mockAi = false
    )

    private fun receipt(
        total: BigDecimal = BigDecimal("1.0000"),
        subtotal: BigDecimal? = BigDecimal("1.0000"),
        tax: BigDecimal? = null,
        lineItems: List<LineItem> = listOf(LineItem("Item", BigDecimal.ONE, BigDecimal.ONE)),
        fieldsNeedingReview: List<String> = emptyList()
    ) = ExtractedReceiptData(
        merchantName = "Merchant",
        merchantCategoryHint = null,
        date = null,
        currency = "MYR",
        lineItems = lineItems,
        subtotal = subtotal,
        tax = tax,
        total = total,
        paymentMethod = "unknown",
        confidence = "high",
        fieldsNeedingReview = fieldsNeedingReview
    )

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
