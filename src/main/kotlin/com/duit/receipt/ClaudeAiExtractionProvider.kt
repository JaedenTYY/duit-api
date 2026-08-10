package com.duit.receipt

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class ClaudeAiExtractionProvider(
    @Value("\${anthropic.api-key:}") private val apiKey: String,
    @Value("\${anthropic.base-url:https://api.anthropic.com}") private val baseUrl: String,
    @Value("\${anthropic.model:claude-sonnet-4-20250514}") private val model: String,
    private val objectMapper: ObjectMapper
) : AiExtractionProvider {
    override val name = "claude"

    private val client by lazy { WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build() }

    override suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData {
        if (apiKey.isBlank()) {
            throw ReceiptProcessingException("Claude AI provider is selected but CLAUDE_API_KEY is not configured")
        }

        val firstResponseText = requestClaude(buildMessagesRequest(ocrText, ocrConfidence))
        return try {
            parseExtraction(firstResponseText)
        } catch (_: Exception) {
            val retryResponseText = requestClaude(buildJsonRepairRequest(ocrText, ocrConfidence, firstResponseText, null))
            try {
                parseExtraction(retryResponseText)
            } catch (_: Exception) {
                throw ReceiptProcessingException("Claude extraction response was invalid after retry")
            }
        }
    }

    private suspend fun requestClaude(request: Map<String, Any>): String {
        val response = try {
            client.post()
                .uri("/v1/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .awaitBody<AnthropicResponse>()
        } catch (_: Exception) {
            throw ReceiptProcessingException("Claude API request failed")
        }
        return response.content.firstOrNull()?.text
            ?: throw ReceiptProcessingException("Claude response did not contain extraction text")
    }

    fun buildMessagesRequest(ocrText: String, ocrConfidence: Double) = mapOf(
        "model" to model,
        "max_tokens" to 1600,
        "temperature" to 0,
        "system" to CLAUDE_EXTRACTION_SYSTEM_PROMPT,
        "messages" to listOf(
            mapOf(
                "role" to "user",
                "content" to """
                    OCR confidence: $ocrConfidence

                    Extract structured receipt data from this OCR text:

                    $ocrText
                """.trimIndent()
            )
        )
    )

    fun buildJsonRepairRequest(
        ocrText: String,
        ocrConfidence: Double,
        previousResponse: String,
        parseError: String?
    ) = mapOf(
        "model" to model,
        "max_tokens" to 1600,
        "temperature" to 0,
        "system" to CLAUDE_EXTRACTION_SYSTEM_PROMPT,
        "messages" to listOf(
            mapOf(
                "role" to "user",
                "content" to """
                    OCR confidence: $ocrConfidence

                    Extract structured receipt data from this OCR text:

                    $ocrText
                """.trimIndent()
            ),
            mapOf("role" to "assistant", "content" to previousResponse),
            mapOf(
                "role" to "user",
                "content" to "The previous response was not valid parseable JSON (${parseError ?: "unknown parse error"}). Return only the corrected JSON object."
            )
        )
    )

    fun parseExtraction(responseText: String): ExtractedReceiptData {
        val payload = objectMapper.readValue<ClaudeReceiptPayload>(stripMarkdownFences(responseText))
        val fieldsNeedingReview = payload.fieldsNeedingReview.toMutableSet()

        if (payload.merchantName.isNullOrBlank()) fieldsNeedingReview += "merchant_name"
        if (payload.totalAmount == null) fieldsNeedingReview += "total_amount"

        val lineItems = payload.items.map { item ->
            val quantity = when {
                item.quantity == null -> 1.also { fieldsNeedingReview += "items" }
                item.quantity <= 0 -> throw ReceiptProcessingException("Claude extraction returned an invalid item quantity")
                else -> item.quantity
            }
            val linePrice = item.price ?: BigDecimal.ZERO.also { fieldsNeedingReview += "items" }
            val unitPrice = linePrice.divide(BigDecimal(quantity), 4, RoundingMode.HALF_UP)
            LineItem(
                name = item.name?.trim().takeUnless { it.isNullOrBlank() } ?: "Unclear item",
                qty = BigDecimal(quantity),
                unitPrice = unitPrice
            )
        }

        val confidence = when (payload.extractionConfidence?.lowercase()) {
            "high", "medium", "low" -> payload.extractionConfidence.lowercase()
            else -> "low"
        }.let { parsedConfidence ->
            if (payload.totalAmount == null || fieldsNeedingReview.isNotEmpty()) {
                listOf(parsedConfidence, "low").minBy { confidenceRank(it) }
            } else {
                parsedConfidence
            }
        }

        return ExtractedReceiptData(
            merchantName = payload.merchantName?.trim(),
            merchantCategoryHint = payload.merchantCategoryHint?.trim(),
            date = payload.receiptDate,
            currency = payload.currency?.uppercase() ?: "MYR",
            lineItems = lineItems,
            subtotal = payload.subtotal,
            tax = payload.taxAmount,
            serviceCharge = payload.serviceCharge,
            discountAmount = payload.discountAmount,
            total = payload.totalAmount ?: BigDecimal.ZERO,
            paymentMethod = payload.paymentMethod?.lowercase() ?: "unknown",
            confidence = confidence,
            fieldsNeedingReview = fieldsNeedingReview.toList().sorted()
        )
    }

    private fun stripMarkdownFences(responseText: String): String {
        val withoutFences = responseText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val start = withoutFences.indexOf('{')
        val end = withoutFences.lastIndexOf('}')
        return if (start >= 0 && end >= start) withoutFences.substring(start, end + 1) else withoutFences
    }

    private fun confidenceRank(confidence: String) = when (confidence) {
        "low" -> 0
        "medium" -> 1
        "high" -> 2
        else -> 0
    }

    companion object {
        private const val CLAUDE_EXTRACTION_SYSTEM_PROMPT = """
        You are a receipt data extraction engine for Southeast Asian receipts.
        Return ONLY valid JSON with no preamble, no explanation, and no markdown code fences.

        Required JSON schema:
        {
          "merchant_name": "string or null",
          "merchant_category_hint": "string or null",
          "receipt_date": "YYYY-MM-DD or null",
          "currency": "MYR or SGD or IDR or USD or THB",
          "items": [
            { "name": "string", "price": "decimal string", "quantity": "integer" }
          ],
          "subtotal": "decimal string or null",
          "tax_amount": "decimal string or null",
          "service_charge": "decimal string or null",
          "discount_amount": "decimal string or null",
          "total_amount": "decimal string or null",
          "payment_method": "cash or card or ewallet or unknown",
          "extraction_confidence": "high or medium or low",
          "fields_needing_review": ["field names you are unsure about"]
        }

        Rules:
        - currency defaults to MYR if the receipt appears Malaysian
        - item price is the item row total after quantity, not a guessed unit price
        - use decimal strings for all money values; never use floating point words
        - if OCR text is too garbled to confidently extract a field, set that field to null and add it to fields_needing_review
        - do not invent totals, taxes, item names, or merchant names
        - low confidence is always better than invented data for this finance application
        - Return ONLY the JSON object. No other text.
        """
    }

    data class AnthropicResponse(val content: List<AnthropicContent>)
    data class AnthropicContent(val text: String)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeReceiptPayload(
    @JsonProperty("merchant_name")
    val merchantName: String? = null,
    @JsonProperty("merchant_category_hint")
    val merchantCategoryHint: String? = null,
    @JsonProperty("receipt_date")
    val receiptDate: String? = null,
    val currency: String? = null,
    val items: List<ClaudeReceiptItem> = emptyList(),
    val subtotal: BigDecimal? = null,
    @JsonProperty("tax_amount")
    val taxAmount: BigDecimal? = null,
    @JsonProperty("service_charge")
    val serviceCharge: BigDecimal? = null,
    @JsonProperty("discount_amount")
    val discountAmount: BigDecimal? = null,
    @JsonProperty("total_amount")
    val totalAmount: BigDecimal? = null,
    @JsonProperty("payment_method")
    val paymentMethod: String? = null,
    @JsonProperty("extraction_confidence")
    val extractionConfidence: String? = null,
    @JsonProperty("fields_needing_review")
    val fieldsNeedingReview: List<String> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeReceiptItem(
    val name: String? = null,
    val price: BigDecimal? = null,
    val quantity: Int? = null
)
