package com.duit.receipt

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class GeminiAiExtractionProviderTest {
    private val objectMapper = jacksonObjectMapper()
    private val provider = GeminiAiExtractionProvider(
        apiKey = "test-key",
        baseUrl = "https://gemini.example",
        model = "gemini-test",
        objectMapper = objectMapper
    )

    @Test
    fun `builds generate content request with OCR confidence and review contract`() {
        val request = provider.buildGenerateContentRequest("Cafe\nTotal 42.00", 0.32)

        assertTrue(request.systemInstruction.parts.single().text.contains("fields_needing_review"))
        assertTrue(request.systemInstruction.parts.single().text.contains("set that field to null"))
        assertEquals("user", request.contents.single().role)
        assertTrue(request.contents.single().parts.single().text.contains("OCR confidence: 0.32"))
        assertTrue(request.contents.single().parts.single().text.contains("Cafe\nTotal 42.00"))
        assertEquals(BigDecimal.ZERO, request.generationConfig.temperature)
        assertEquals("application/json", request.generationConfig.responseMimeType)
        assertEquals(1600, request.generationConfig.maxOutputTokens)
    }

    @Test
    fun `parses fenced Gemini JSON into internal receipt data`() {
        val data = provider.parseExtraction(
            """
            ```json
            {
              "merchant_name": "Kedai Gemini",
              "merchant_category_hint": "Restaurant",
              "receipt_date": "2026-07-08",
              "currency": "myr",
              "items": [
                {"name": "Nasi Lemak", "price": "13.00", "quantity": "2"}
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

        assertEquals("Kedai Gemini", data.merchantName)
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
    fun `marks missing total and merchant for review instead of guessing`() {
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

    @Test
    fun `downgrades high confidence when arithmetic is suspicious`() {
        val data = provider.parseExtraction(
            """
            {
              "merchant_name": "Math Cafe",
              "items": [
                {"name": "Coffee", "price": "10.00", "quantity": "1"}
              ],
              "subtotal": "10.00",
              "tax_amount": "1.00",
              "service_charge": "0.00",
              "discount_amount": "0.00",
              "total_amount": "20.00",
              "extraction_confidence": "high",
              "fields_needing_review": []
            }
            """.trimIndent()
        )

        assertEquals("medium", data.confidence)
        assertEquals(listOf("total_amount"), data.fieldsNeedingReview)
    }

    @Test
    fun `marks low OCR confidence as reviewable`() {
        val data = provider.parseExtraction(
            """
            {
              "merchant_name": "Blurry Cafe",
              "items": [{"name": "Coffee", "price": "10.00", "quantity": "1"}],
              "subtotal": "10.00",
              "total_amount": "10.00",
              "extraction_confidence": "high",
              "fields_needing_review": []
            }
            """.trimIndent(),
            ocrConfidence = 0.41
        )

        assertEquals("medium", data.confidence)
        assertEquals(listOf("ocr_text"), data.fieldsNeedingReview)
    }

    @Test
    fun `retries once when Gemini returns invalid JSON`() = runBlocking {
        val requestCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/") { exchange ->
            val response = if (requestCount.incrementAndGet() == 1) {
                geminiResponse("not json")
            } else {
                geminiResponse(
                    """
                    {
                      "merchant_name": "Retry Cafe",
                      "currency": "MYR",
                      "items": [{"name": "Tea", "price": "5.50", "quantity": "1"}],
                      "subtotal": "5.50",
                      "total_amount": "5.50",
                      "payment_method": "unknown",
                      "extraction_confidence": "high",
                      "fields_needing_review": []
                    }
                    """.trimIndent()
                )
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()

        try {
            val retryingProvider = GeminiAiExtractionProvider(
                apiKey = "test-key",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                model = "gemini-test",
                objectMapper = objectMapper
            )

            val data = retryingProvider.extract("Retry Cafe\nTea 5.50\nTotal 5.50", 0.94)

            assertEquals(2, requestCount.get())
            assertEquals("Retry Cafe", data.merchantName)
            assertEquals(BigDecimal("5.50"), data.total)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `rejects blank OCR text before Gemini request`() {
        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { provider.extract("   ", 0.9) }
        }

        assertEquals("OCR text must not be blank before Gemini extraction", error.message)
    }

    @Test
    fun `rejects OCR text that exceeds configured limit before Gemini request`() {
        val limitedProvider = GeminiAiExtractionProvider(
            apiKey = "test-key",
            baseUrl = "https://gemini.example",
            model = "gemini-test",
            objectMapper = objectMapper,
            maxOcrChars = 8
        )

        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { limitedProvider.extract("123456789", 0.9) }
        }

        assertEquals("OCR text exceeds Gemini extraction limit of 8 characters", error.message)
    }

    private fun geminiResponse(text: String): String = objectMapper.writeValueAsString(
        GeminiGenerateContentResponse(
            candidates = listOf(
                GeminiCandidate(
                    content = GeminiResponseContent(
                        parts = listOf(GeminiResponsePart(text = text))
                    )
                )
            )
        )
    )
}
