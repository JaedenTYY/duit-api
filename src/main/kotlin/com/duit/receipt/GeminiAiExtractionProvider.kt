package com.duit.receipt

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import com.duit.provider.*
import java.util.concurrent.CancellationException
import kotlinx.coroutines.reactor.awaitSingle
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class GeminiAiExtractionProvider(
    @Value("\${gemini.api-key:}") private val apiKey: String,
    @Value("\${gemini.base-url:https://generativelanguage.googleapis.com}") private val baseUrl: String,
    @Value("\${gemini.model:gemini-flash-lite-latest}") private val model: String,
    private val objectMapper: ObjectMapper,
    @Value("\${gemini.max-output-tokens:1600}") private val maxOutputTokens: Int = 1600,
    @Value("\${gemini.request-timeout-seconds:30}") private val requestTimeoutSeconds: Long = 30,
    @Value("\${receipt.max-ocr-chars:12000}") private val maxOcrChars: Int = 12000
) : AiExtractionProvider {
    override val name = "gemini"

    private val client by lazy { ProviderHttp.client(baseUrl, seconds = requestTimeoutSeconds) }
    private val moneyTolerance = BigDecimal("0.05")

    override suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData {
        if (apiKey.isBlank()) {
            throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        }
        validateOcrText(ocrText)

        val firstResponseText = requestGemini(buildGenerateContentRequest(ocrText, ocrConfidence))
        return try {
            parseExtraction(firstResponseText, ocrConfidence)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error !is com.fasterxml.jackson.core.JsonProcessingException) {
                throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            if (firstResponseText.length > 64_000) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            val retryResponseText = requestGemini(buildJsonRepairRequest(ocrText, ocrConfidence, firstResponseText, null))
            try {
                parseExtraction(retryResponseText, ocrConfidence)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
        }
    }

    private suspend fun requestGemini(request: GeminiGenerateContentRequest): String {
        val response = try {
            client.post()
                .uri { builder ->
                    builder
                        .path("/v1beta/models/{model}:generateContent")
                        .build(model)
                }
                .header("x-goog-api-key", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .bodyToMono(GeminiGenerateContentResponse::class.java)
                .providerCall(requestTimeoutSeconds)
                .awaitSingle()
        } catch (error: Exception) {
            throw providerError(error)
        }

        return response.candidates
            .firstOrNull()
            ?.content
            ?.parts
            ?.firstNotNullOfOrNull { it.text?.takeIf(String::isNotBlank) }
            ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
    }

    fun buildGenerateContentRequest(ocrText: String, ocrConfidence: Double) = GeminiGenerateContentRequest(
        systemInstruction = GeminiContent(parts = listOf(GeminiPart(text = GEMINI_EXTRACTION_SYSTEM_PROMPT))),
        contents = listOf(
            GeminiContent(
                role = "user",
                parts = listOf(
                    GeminiPart(
                        text = """
                            OCR confidence: $ocrConfidence

                            Extract structured receipt data from this OCR text:

                            $ocrText
                        """.trimIndent()
                    )
                )
            )
        ),
        generationConfig = GeminiGenerationConfig(
            temperature = BigDecimal.ZERO,
            responseMimeType = "application/json",
            maxOutputTokens = maxOutputTokens.coerceIn(256, 4096)
        )
    )

    fun buildJsonRepairRequest(
        ocrText: String,
        ocrConfidence: Double,
        previousResponse: String,
        parseError: String?
    ) = GeminiGenerateContentRequest(
        systemInstruction = GeminiContent(parts = listOf(GeminiPart(text = GEMINI_EXTRACTION_SYSTEM_PROMPT))),
        contents = listOf(
            GeminiContent(
                role = "user",
                parts = listOf(
                    GeminiPart(
                        text = """
                            OCR confidence: $ocrConfidence

                            Extract structured receipt data from this OCR text:

                            $ocrText
                        """.trimIndent()
                    )
                )
            ),
            GeminiContent(role = "model", parts = listOf(GeminiPart(text = previousResponse))),
            GeminiContent(
                role = "user",
                parts = listOf(
                    GeminiPart(
                        text = "The previous response was not valid parseable JSON (${parseError ?: "unknown parse error"}). Return only the corrected JSON object."
                    )
                )
            )
        ),
        generationConfig = GeminiGenerationConfig(
            temperature = BigDecimal.ZERO,
            responseMimeType = "application/json",
            maxOutputTokens = maxOutputTokens.coerceIn(256, 4096)
        )
    )

    fun parseExtraction(responseText: String, ocrConfidence: Double = 1.0): ExtractedReceiptData {
        val payload = objectMapper.readerFor(GeminiReceiptPayload::class.java)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue<GeminiReceiptPayload>(stripMarkdownFences(responseText))
        val fieldsNeedingReview = payload.fieldsNeedingReview.toMutableSet()

        if (payload.merchantName.isNullOrBlank()) fieldsNeedingReview += "merchant_name"
        if (ocrConfidence < 0.5) fieldsNeedingReview += "ocr_text"

        val lineItems = payload.items.map { item ->
            val quantity = when {
                item.quantity == null -> BigDecimal.ONE.also { fieldsNeedingReview += "items" }
                item.quantity <= BigDecimal.ZERO -> throw ReceiptProcessingException(
                    "Gemini extraction returned an invalid item quantity"
                )
                else -> item.quantity
            }
            val linePrice = when {
                item.price == null -> BigDecimal.ZERO.also { fieldsNeedingReview += "items" }
                item.price < BigDecimal.ZERO -> throw ReceiptProcessingException(
                    "Gemini extraction returned a negative item price"
                )
                else -> item.price
            }
            com.duit.financial.FinancialDecimalPolicy.validateQuantity(quantity)
            com.duit.financial.FinancialDecimalPolicy.validateNonNegativeAmount(linePrice, "item.price")
            val itemName = item.name?.trim().takeUnless { it.isNullOrBlank() }
                ?: "Unclear item".also { fieldsNeedingReview += "items" }

            LineItem(
                name = itemName,
                qty = quantity,
                unitPrice = linePrice.divide(quantity, 4, RoundingMode.HALF_UP)
            )
        }

        val total = nonNegativeMoney(payload.totalAmount, "total_amount", fieldsNeedingReview) ?: BigDecimal.ZERO
        val subtotal = nonNegativeMoney(payload.subtotal, "subtotal", fieldsNeedingReview)
        val tax = nonNegativeMoney(payload.taxAmount, "tax_amount", fieldsNeedingReview)
        val serviceCharge = nonNegativeMoney(payload.serviceCharge, "service_charge", fieldsNeedingReview)
        val discountAmount = nonNegativeMoney(payload.discountAmount, "discount_amount", fieldsNeedingReview)

        validateArithmetic(
            lineItems = lineItems,
            subtotal = subtotal,
            tax = tax,
            serviceCharge = serviceCharge,
            discountAmount = discountAmount,
            total = total,
            totalWasPresent = payload.totalAmount != null && payload.totalAmount >= BigDecimal.ZERO,
            fieldsNeedingReview = fieldsNeedingReview
        )

        val parsedConfidence = when (payload.extractionConfidence?.lowercase()) {
            "high", "medium", "low" -> payload.extractionConfidence.lowercase()
            else -> "low"
        }
        val confidence = when {
            payload.totalAmount == null || payload.totalAmount < BigDecimal.ZERO -> "low"
            payload.merchantName.isNullOrBlank() -> "low"
            fieldsNeedingReview.isNotEmpty() && parsedConfidence == "high" -> "medium"
            else -> parsedConfidence
        }

        return ExtractedReceiptData(
            merchantName = payload.merchantName?.trim(),
            merchantCategoryHint = payload.merchantCategoryHint?.trim(),
            date = payload.receiptDate,
            currency = payload.currency?.uppercase() ?: "MYR",
            lineItems = lineItems,
            subtotal = subtotal,
            tax = tax,
            serviceCharge = serviceCharge,
            discountAmount = discountAmount,
            total = total,
            paymentMethod = payload.paymentMethod?.lowercase() ?: "unknown",
            confidence = confidence,
            fieldsNeedingReview = fieldsNeedingReview.toList().sorted()
        )
    }

    private fun validateArithmetic(
        lineItems: List<LineItem>,
        subtotal: BigDecimal?,
        tax: BigDecimal?,
        serviceCharge: BigDecimal?,
        discountAmount: BigDecimal?,
        total: BigDecimal,
        totalWasPresent: Boolean,
        fieldsNeedingReview: MutableSet<String>
    ) {
        val itemSubtotal = lineItems.fold(BigDecimal.ZERO) { sum, item ->
            sum + item.qty.multiply(item.unitPrice)
        }

        if (lineItems.isNotEmpty() && subtotal != null && differs(itemSubtotal, subtotal)) {
            fieldsNeedingReview += "items"
            fieldsNeedingReview += "subtotal"
        }

        val base = subtotal ?: itemSubtotal.takeIf { lineItems.isNotEmpty() }
        if (totalWasPresent && base != null) {
            val expectedTotal = base
                .add(tax ?: BigDecimal.ZERO)
                .add(serviceCharge ?: BigDecimal.ZERO)
                .subtract(discountAmount ?: BigDecimal.ZERO)
            if (differs(expectedTotal, total)) {
                fieldsNeedingReview += "total_amount"
            }
        }
    }

    private fun differs(left: BigDecimal, right: BigDecimal): Boolean =
        left.subtract(right).abs() > moneyTolerance

    private fun nonNegativeMoney(
        value: BigDecimal?,
        fieldName: String,
        fieldsNeedingReview: MutableSet<String>
    ): BigDecimal? {
        if (value == null) {
            if (fieldName == "total_amount") fieldsNeedingReview += fieldName
            return null
        }
        if (value < BigDecimal.ZERO) {
            fieldsNeedingReview += fieldName
            return null
        }
        return value
    }

    private fun stripMarkdownFences(responseText: String): String {
        val withoutFences = responseText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        return withoutFences
    }

    private fun validateOcrText(ocrText: String) {
        if (ocrText.isBlank()) {
            throw ReceiptProcessingException("OCR text must not be blank before Gemini extraction")
        }
        if (ocrText.length > maxOcrChars) {
            throw ReceiptProcessingException("OCR text exceeds Gemini extraction limit of $maxOcrChars characters")
        }
    }

    companion object {
        private const val GEMINI_EXTRACTION_SYSTEM_PROMPT = """
        You are a receipt data extraction engine for Southeast Asian receipts.
        Return ONLY valid JSON with no preamble, no explanation, and no markdown code fences.

        Required JSON schema:
        {
          "merchant_name": "string or null",
          "merchant_category_hint": "string or null",
          "receipt_date": "YYYY-MM-DD or null",
          "currency": "MYR or SGD or IDR or USD or THB",
          "items": [
            { "name": "string", "price": "decimal string", "quantity": "decimal string" }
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
        - use decimal strings for all money values; never use binary floating point numbers
        - if OCR text is too garbled to confidently extract a field, set that field to null and add it to fields_needing_review
        - do not invent totals, taxes, item names, merchant names, or payment methods
        - low confidence is always better than invented data for this finance application
        - Return ONLY the JSON object. No other text.
        """
    }
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class GeminiGenerateContentRequest(
    val systemInstruction: GeminiContent,
    val contents: List<GeminiContent>,
    val generationConfig: GeminiGenerationConfig
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class GeminiContent(
    val role: String? = null,
    val parts: List<GeminiPart>
)

data class GeminiPart(val text: String)

data class GeminiGenerationConfig(
    val temperature: BigDecimal,
    val responseMimeType: String,
    val maxOutputTokens: Int
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GeminiGenerateContentResponse(val candidates: List<GeminiCandidate> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class GeminiCandidate(val content: GeminiResponseContent? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GeminiResponseContent(val parts: List<GeminiResponsePart> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class GeminiResponsePart(val text: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GeminiReceiptPayload(
    @JsonProperty("merchant_name")
    val merchantName: String? = null,
    @JsonProperty("merchant_category_hint")
    val merchantCategoryHint: String? = null,
    @JsonProperty("receipt_date")
    val receiptDate: String? = null,
    val currency: String? = null,
    val items: List<GeminiReceiptItem> = emptyList(),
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
data class GeminiReceiptItem(
    val name: String? = null,
    val price: BigDecimal? = null,
    val quantity: BigDecimal? = null
)
