package com.duit.receipt

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class QwenAiExtractionProviderTest {
    private val provider = QwenAiExtractionProvider(
        apiKey = "test-key",
        baseUrl = "https://qwen.example/v1",
        model = "qwen-test",
        objectMapper = jacksonObjectMapper()
    )

    @Test
    fun `maps OCR text to OpenAI compatible chat completion request`() {
        val request = provider.buildChatCompletionRequest("Shop\nTotal 12.50", 0.73)

        assertEquals("qwen-test", request.model)
        assertEquals("system", request.messages[0].role)
        assertEquals(QwenAiExtractionProvider.STRICT_SYSTEM_PROMPT, request.messages[0].content)
        assertEquals("user", request.messages[1].role)
        assertEquals(true, request.messages[1].content.contains("Shop\nTotal 12.50"))
        assertEquals(true, request.messages[1].content.contains("OCR confidence: 0.73"))
        assertEquals(mapOf("type" to "json_object"), request.response_format)
    }

    @Test
    fun `parses Qwen response JSON into internal receipt data`() {
        val response = QwenChatCompletionResponse(
            choices = listOf(
                QwenChoice(
                    QwenMessage(
                        """
                        {
                          "merchantName": "Kedai Qwen",
                          "receiptDate": "2026-07-08",
                          "currency": "myr",
                          "items": [
                            {"itemName": "Nasi Lemak", "quantity": 2, "unitPrice": 6.50, "totalPrice": 13.00}
                          ],
                          "subtotal": 13.00,
                          "taxAmount": 0.78,
                          "serviceCharge": 1.30,
                          "discountAmount": 0.50,
                          "totalAmount": 14.58,
                          "confidence": "HIGH"
                        }
                        """.trimIndent()
                    )
                )
            )
        )

        val data = provider.parseChatCompletionResponse(response)

        assertEquals("Kedai Qwen", data.merchantName)
        assertEquals("2026-07-08", data.date)
        assertEquals("MYR", data.currency)
        assertEquals("Nasi Lemak", data.lineItems.single().name)
        assertEquals(BigDecimal("2"), data.lineItems.single().qty)
        assertEquals(BigDecimal("6.50"), data.lineItems.single().unitPrice)
        assertEquals(BigDecimal("0.50"), data.discountAmount)
        assertEquals(BigDecimal("14.58"), data.total)
        assertEquals("high", data.confidence)
    }
}
