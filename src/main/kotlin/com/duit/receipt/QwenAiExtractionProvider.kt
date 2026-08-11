package com.duit.receipt

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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
class QwenAiExtractionProvider(
    @Value("\${qwen.api-key:}") private val apiKey: String,
    @Value("\${qwen.base-url:https://dashscope-intl.aliyuncs.com/compatible-mode/v1}") private val baseUrl: String,
    @Value("\${qwen.model:qwen-plus}") private val model: String,
    private val objectMapper: ObjectMapper
) : AiExtractionProvider {
    override val name = "qwen"

    private val client by lazy { WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build() }

    override suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData {
        if (apiKey.isBlank()) {
            throw ReceiptProcessingException("Qwen AI provider is selected but QWEN_API_KEY is not configured")
        }

        val response = try {
            client.post()
                .uri("/chat/completions")
                .header("Authorization", "Bearer $apiKey")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(buildChatCompletionRequest(ocrText, ocrConfidence))
                .retrieve()
                .awaitBody<QwenChatCompletionResponse>()
        } catch (_: Exception) {
            throw ReceiptProcessingException("Qwen API request failed")
        }

        return parseChatCompletionResponse(response)
    }

    fun buildChatCompletionRequest(ocrText: String, ocrConfidence: Double) = QwenChatCompletionRequest(
        model = model,
        messages = listOf(
            ChatMessage("system", STRICT_SYSTEM_PROMPT),
            ChatMessage("user", buildUserPrompt(ocrText, ocrConfidence))
        ),
        temperature = BigDecimal("0"),
        response_format = mapOf("type" to "json_object")
    )

    fun parseChatCompletionResponse(response: QwenChatCompletionResponse): ExtractedReceiptData {
        val content = response.choices.firstOrNull()?.message?.content
            ?: throw ReceiptProcessingException("Qwen response did not contain a message")
        val payload = try {
            objectMapper.readValue<QwenReceiptPayload>(content)
        } catch (_: Exception) {
            throw ReceiptProcessingException("Qwen extraction response was invalid")
        }

        val items = payload.items.map {
            val quantity = it.quantity?.takeIf { value -> value > BigDecimal.ZERO }
                ?: throw ReceiptProcessingException("Qwen extraction response contained an invalid item quantity")
            val unitPrice = it.unitPrice ?: it.totalPrice?.divide(quantity, 4, RoundingMode.HALF_UP)
                ?: throw ReceiptProcessingException("Qwen extraction response did not include an item price")
            LineItem(
                name = it.itemName?.trim().orEmpty(),
                qty = quantity,
                unitPrice = unitPrice
            )
        }

        val total = payload.totalAmount
            ?: throw ReceiptProcessingException("Qwen extraction response did not include totalAmount")

        return ExtractedReceiptData(
            merchantName = payload.merchantName?.trim(),
            merchantCategoryHint = null,
            date = payload.receiptDate,
            currency = payload.currency?.uppercase() ?: "MYR",
            lineItems = items,
            subtotal = payload.subtotal,
            tax = payload.taxAmount,
            serviceCharge = payload.serviceCharge,
            discountAmount = payload.discountAmount,
            total = total,
            paymentMethod = "unknown",
            confidence = payload.confidence?.lowercase() ?: "low"
        )
    }

    private fun buildUserPrompt(ocrText: String, ocrConfidence: Double) = """
        Extract receipt data from the OCR text below.
        OCR confidence: $ocrConfidence.

        Return exactly this JSON shape:
        {
          "merchantName": string or null,
          "receiptDate": "YYYY-MM-DD" or null,
          "currency": string or null,
          "items": [{"itemName": string, "quantity": number, "unitPrice": number, "totalPrice": number}],
          "subtotal": number or null,
          "taxAmount": number or null,
          "serviceCharge": number or null,
          "discountAmount": number or null,
          "totalAmount": number,
          "confidence": "high" or "medium" or "low"
        }

        OCR text:
        $ocrText
    """.trimIndent()

    companion object {
        const val STRICT_SYSTEM_PROMPT = "You extract structured receipt data from OCR text. Return only valid JSON. Do not include markdown."
    }
}

data class QwenChatCompletionRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val temperature: BigDecimal,
    val response_format: Map<String, String>
)

data class ChatMessage(val role: String, val content: String)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenChatCompletionResponse(val choices: List<QwenChoice> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenChoice(val message: QwenMessage? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenMessage(val content: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenReceiptPayload(
    val merchantName: String? = null,
    val receiptDate: String? = null,
    val currency: String? = null,
    val items: List<QwenReceiptItem> = emptyList(),
    val subtotal: BigDecimal? = null,
    val taxAmount: BigDecimal? = null,
    val serviceCharge: BigDecimal? = null,
    val discountAmount: BigDecimal? = null,
    val totalAmount: BigDecimal? = null,
    val confidence: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenReceiptItem(
    val itemName: String? = null,
    val quantity: BigDecimal? = null,
    val unitPrice: BigDecimal? = null,
    val totalPrice: BigDecimal? = null
)
