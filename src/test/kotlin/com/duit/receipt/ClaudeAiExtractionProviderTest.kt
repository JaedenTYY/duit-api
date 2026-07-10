package com.duit.receipt

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class ClaudeAiExtractionProviderTest {
    private val provider = ClaudeAiExtractionProvider(
        apiKey = "test-key",
        baseUrl = "https://anthropic.example",
        model = "claude-test",
        objectMapper = jacksonObjectMapper()
    )

    @Test
    fun `builds messages request with OCR confidence and review contract`() {
        val request = provider.buildMessagesRequest("Cafe\nTotal 42.00", 0.32)

        assertEquals("claude-test", request["model"])
        assertEquals(1600, request["max_tokens"])
        assertTrue(request["system"].toString().contains("fields_needing_review"))
        assertTrue(request["system"].toString().contains("set that field to null"))
        assertTrue(request["messages"].toString().contains("OCR confidence: 0.32"))
        assertTrue(request["messages"].toString().contains("Cafe\nTotal 42.00"))
    }

    @Test
    fun `parses fenced Claude JSON into internal receipt data`() {
        val data = provider.parseExtraction(
            """
            ```json
            {
              "merchant_name": "Kedai Claude",
              "merchant_category_hint": "Restaurant",
              "receipt_date": "2026-07-08",
              "currency": "myr",
              "items": [
                {"name": "Nasi Lemak", "price": "13.00", "quantity": 2}
              ],
              "subtotal": "13.00",
              "tax_amount": "0.78",
              "service_charge": "1.30",
              "discount_amount": "0.50",
              "total_amount": "14.58",
              "payment_method": "card",
              "extraction_confidence": "high",
              "fields_needing_review": []
            }
            ```
            """.trimIndent()
        )

        assertEquals("Kedai Claude", data.merchantName)
        assertEquals("Restaurant", data.merchantCategoryHint)
        assertEquals("2026-07-08", data.date)
        assertEquals("MYR", data.currency)
        assertEquals("Nasi Lemak", data.lineItems.single().name)
        assertEquals(BigDecimal("2"), data.lineItems.single().qty)
        assertEquals(BigDecimal("6.5000"), data.lineItems.single().unitPrice)
        assertEquals(BigDecimal("0.50"), data.discountAmount)
        assertEquals(BigDecimal("14.58"), data.total)
        assertEquals("card", data.paymentMethod)
        assertEquals("high", data.confidence)
        assertEquals(emptyList<String>(), data.fieldsNeedingReview)
    }

    @Test
    fun `marks missing critical fields for review instead of guessing`() {
        val data = provider.parseExtraction(
            """
            {
              "merchant_name": null,
              "items": [],
              "subtotal": null,
              "tax_amount": null,
              "service_charge": null,
              "total_amount": null,
              "extraction_confidence": "medium",
              "fields_needing_review": ["subtotal"]
            }
            """.trimIndent()
        )

        assertEquals(BigDecimal.ZERO, data.total)
        assertEquals("low", data.confidence)
        assertEquals(listOf("merchant_name", "subtotal", "total_amount"), data.fieldsNeedingReview)
    }
}
