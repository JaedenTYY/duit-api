package com.duit.receipt.ocr

import com.duit.category.CategoryRepository
import com.duit.receipt.ParsedReceipt
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.awaitFirst
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient

@Service
class ExpenseOcrService(
    private val categoryRepository: CategoryRepository,
    private val visionExtractor: GoogleVisionTextExtractor,
    private val merchantMatcher: OcrMerchantMatcher,
    private val objectMapper: ObjectMapper,
    @Value("\${gemini.api.key:YOUR_API_KEY_HERE}") private val geminiApiKey: String
) {
    private val webClient = WebClient.builder().baseUrl("https://generativelanguage.googleapis.com").build()

    suspend fun parse(imageBytes: ByteArray): Pair<ParsedReceipt, String> {
        // 1. Google Vision OCR
        val rawText = visionExtractor.extractText(imageBytes)

        // 2. Fetch Contextual Guardrails (Valid Categories)
        val validCategories = categoryRepository.findAll().toList().joinToString(",") { it.name }

        // 3. Gemini LLM Data Extraction
        val prompt = """
            You are an expert accounting AI. Parse the following OCR text from a receipt.
            Extract the data exactly into this JSON format matching the ParsedReceipt schema.
            CRITICAL: For the "category" field in each line item, you MUST strictly choose one from this list: [$validCategories].
            If you are unsure, pick the closest one. Do not hallucinate categories outside this list.
            
            Format:
            {
                "merchant": "string",
                "branch": "string | null",
                "brn": "string | null",
                "sstNo": "string | null",
                "date": "yyyy-MM-dd'T'HH:mm:ss | null",
                "receiptRef": "string | null",
                "lineItems": [
                    { "qty": 1, "description": "string", "unitPrice": 0.0, "lineTotal": 0.0, "category": "string" }
                ],
                "discount": 0.0 | null,
                "subtotal": 0.0 | null,
                "serviceCharge": 0.0 | null,
                "sst": 0.0 | null,
                "rounding": 0.0 | null,
                "total": 0.0,
                "paymentMethod": "string | null"
            }
            
            OCR Text:
            $rawText
        """.trimIndent()

        val requestBody = mapOf(
            "contents" to listOf(
                mapOf("parts" to listOf(mapOf("text" to prompt)))
            ),
            "generationConfig" to mapOf(
                "responseMimeType" to "application/json"
            )
        )

        val responseJson = webClient.post()
            .uri("/v1beta/models/gemini-1.5-flash:generateContent?key=$geminiApiKey")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(requestBody)
            .retrieve()
            .bodyToMono(String::class.java)
            .awaitFirst()

        // Parse LLM Response
        val geminiResponse = objectMapper.readTree(responseJson)
        val extractedJsonText = geminiResponse
            .path("candidates").get(0)
            .path("content")
            .path("parts").get(0)
            .path("text").asText()
            
        var parsedReceipt = objectMapper.readValue(extractedJsonText, ParsedReceipt::class.java)

        // 4. Fuzzy Match Merchant
        val matchedMerchant = merchantMatcher.findBestMatch(parsedReceipt.merchant)
        if (matchedMerchant != null) {
            // Replace the raw OCR string with the canonical database merchant name
            parsedReceipt = parsedReceipt.copy(merchant = matchedMerchant.canonical)
        }

        return Pair(parsedReceipt, rawText)
    }

    fun computeConfidence(receipt: ParsedReceipt): String {
        var score = 0.0
        if (receipt.total > java.math.BigDecimal.ZERO) score += 0.3
        if (receipt.date != null) score += 0.2
        if (receipt.merchant != "Unknown") score += 0.2
        if (receipt.lineItems.isNotEmpty()) score += 0.2
        
        val itemsSum = receipt.lineItems.sumOf { it.lineTotal }
        if (receipt.subtotal != null && receipt.subtotal.subtract(itemsSum).abs() < java.math.BigDecimal("0.10")) {
            score += 0.1
        }
        
        return when {
            score >= 0.8 -> "high"
            score >= 0.5 -> "medium"
            else -> "low"
        }
    }
}
