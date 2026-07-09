package com.duit.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody

@Component
class ClaudeAiExtractionProvider(
    @Value("\${anthropic.api-key:}") private val apiKey: String,
    @Value("\${anthropic.base-url:https://api.anthropic.com}") private val baseUrl: String,
    @Value("\${anthropic.model:claude-sonnet-4-20250514}") private val model: String,
    private val objectMapper: ObjectMapper
) : AiExtractionProvider {
    override val name = "claude"

    private val client by lazy { WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build() }

    override suspend fun extract(ocrText: String): ExtractedReceiptData {
        if (apiKey.isBlank()) {
            throw ReceiptProcessingException("Claude AI provider is selected but CLAUDE_API_KEY is not configured")
        }

        val response = try {
            client.post()
                .uri("/v1/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(buildMessagesRequest(ocrText))
                .retrieve()
                .awaitBody<AnthropicResponse>()
        } catch (e: Exception) {
            throw ReceiptProcessingException("Claude API error: ${e.message}")
        }

        val jsonText = response.content.firstOrNull()?.text
            ?: throw ReceiptProcessingException("Claude response did not contain extraction text")
        return try {
            objectMapper.readValue(jsonText)
        } catch (e: Exception) {
            throw ReceiptProcessingException("Failed to parse Claude extraction response: ${e.message}")
        }
    }

    fun buildMessagesRequest(ocrText: String) = mapOf(
        "model" to model,
        "max_tokens" to 1024,
        "system" to CLAUDE_EXTRACTION_SYSTEM_PROMPT,
        "messages" to listOf(mapOf("role" to "user", "content" to "Extract from this receipt text:\n\n$ocrText"))
    )

    companion object {
        private const val CLAUDE_EXTRACTION_SYSTEM_PROMPT = """
        You are a receipt data extraction engine for Southeast Asian receipts.
        Extract ONLY the following fields and return ONLY valid JSON with no preamble,
        no explanation, and no markdown code fences.

        Required JSON schema:
        {
          "merchantName": string or null,
          "merchantCategoryHint": string or null,
          "date": "YYYY-MM-DD" or null,
          "currency": "MYR" or "SGD" or "IDR" or "USD" or "THB",
          "lineItems": [{"name": string, "qty": number, "unitPrice": number}],
          "subtotal": number or null,
          "serviceCharge": number or null,
          "tax": number or null,
          "discountAmount": number or null,
          "total": number,
          "paymentMethod": "cash" or "card" or "ewallet" or "unknown",
          "confidence": "high" or "medium" or "low"
        }

        Rules:
        - currency defaults to MYR if the receipt appears Malaysian
        - total is mandatory; infer from subtotal + tax if not stated explicitly
        - If a field cannot be determined, use null
        - low confidence is always better than invented data
        - Return ONLY the JSON object. No other text.
        """
    }

    data class AnthropicResponse(val content: List<AnthropicContent>)
    data class AnthropicContent(val text: String)
}
