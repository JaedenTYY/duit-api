package com.duit.receipt

import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class MockAiExtractionProvider : AiExtractionProvider {
    override val name = "mock"

    override suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData = ExtractedReceiptData(
        merchantName = "Drip & Brew Cafe",
        merchantCategoryHint = "Cafe",
        date = null,
        currency = "MYR",
        lineItems = listOf(
            LineItem("Latte", BigDecimal.ONE, BigDecimal("12.00")),
            LineItem("Iced Matcha", BigDecimal.ONE, BigDecimal("14.00")),
            LineItem("Chicken Sandwich", BigDecimal.ONE, BigDecimal("18.00")),
            LineItem("Burnt Cheesecake", BigDecimal.ONE, BigDecimal("16.00"))
        ),
        subtotal = BigDecimal("60.00"),
        serviceCharge = BigDecimal("6.00"),
        tax = BigDecimal("3.96"),
        total = BigDecimal("69.96"),
        paymentMethod = "card",
        confidence = "high"
    )

    companion object {
        val MOCK_RECEIPT_TEXT = """
            Drip & Brew Cafe
            Latte x1 12.00
            Iced Matcha x1 14.00
            Chicken Sandwich x1 18.00
            Burnt Cheesecake x1 16.00
            Subtotal 60.00
            Service Charge 6.00
            Tax 3.96
            Total 69.96
        """.trimIndent()
    }
}
