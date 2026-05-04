package com.duit.receipt

import com.duit.merchant.MerchantService
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionRepository
import com.duit.transaction.TransactionResponse
import com.duit.category.CategoryRepository
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

@Service
class ReceiptService(
    @Value("\${ocr.service.url}") private val ocrUrl: String,
    @Value("\${anthropic.api-key}") private val anthropicApiKey: String,
    private val receiptExtractionRepository: ReceiptExtractionRepository,
    private val merchantService: MerchantService,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val objectMapper: ObjectMapper
) {
    private val ocrClient = WebClient.builder().baseUrl(ocrUrl).build()
    private val anthropicClient = WebClient.builder().baseUrl("https://api.anthropic.com").build()

    private val moneyScale = 4
    private val rateScale = 6
    private val roundingMode = RoundingMode.HALF_UP

    suspend fun processReceipt(userId: UUID, imageBytes: ByteArray, contentType: String): ReceiptExtractionResponse {
        // STEP 1: OCR
        val bodyBuilder = MultipartBodyBuilder()
        bodyBuilder.part("file", imageBytes).contentType(MediaType.parseMediaType(contentType)).filename("receipt.jpg")

        val ocrResponse = try {
            ocrClient.post()
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(bodyBuilder.build()))
                .retrieve()
                .awaitBody<OcrResponse>()
        } catch (e: Exception) {
            throw ReceiptProcessingException("OCR service unavailable: ${e.message}")
        }

        if (ocrResponse.text.isBlank()) {
            throw ReceiptProcessingException("Could not extract text from image")
        }

        // STEP 2: Claude Extraction
        val anthropicRequest = mapOf(
            "model" to "claude-sonnet-4-20250514",
            "max_tokens" to 1024,
            "system" to CLAUDE_EXTRACTION_SYSTEM_PROMPT,
            "messages" to listOf(mapOf("role" to "user", "content" to "Extract from this receipt text:\n\n${ocrResponse.text}"))
        )

        val anthropicResponse = try {
            anthropicClient.post()
                .uri("/v1/messages")
                .header("x-api-key", anthropicApiKey)
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(anthropicRequest)
                .retrieve()
                .awaitBody<AnthropicResponse>()
        } catch (e: Exception) {
            throw ReceiptProcessingException("Anthropic API error: ${e.message}")
        }

        val jsonText = anthropicResponse.content[0].text
        val extractedData = try {
            objectMapper.readValue<ExtractedReceiptData>(jsonText)
        } catch (e: Exception) {
            throw ReceiptProcessingException("Failed to parse extraction response: ${e.message}")
        }

        // STEP 3: Persist
        val extraction = receiptExtractionRepository.save(
            ReceiptExtraction(
                userId = userId,
                rawOcrText = ocrResponse.text,
                extractedData = objectMapper.writeValueAsString(extractedData),
                confidence = extractedData.confidence,
                status = "pending"
            )
        )

        return ReceiptExtractionResponse(
            extractionId = extraction.id ?: error("Extraction ID null after save"),
            extractedData = extractedData,
            rawOcrText = ocrResponse.text,
            confidence = extractedData.confidence
        )
    }

    @Transactional
    suspend fun confirmExtraction(userId: UUID, request: ConfirmExtractionRequest): TransactionResponse {
        val extraction = receiptExtractionRepository.findByIdAndUserId(request.extractionId, userId)
            ?: throw ReceiptProcessingException("Extraction not found")

        if (extraction.status != "pending") {
            throw ReceiptProcessingException("Extraction already processed")
        }

        val merchantId = request.merchantName?.let { merchantService.findOrCreate(it).id }
        
        val fxRate = when {
            request.currency == "MYR" -> BigDecimal.ONE.setScale(rateScale, roundingMode)
            request.fxRate != null -> request.fxRate.setScale(rateScale, roundingMode)
            else -> throw ReceiptProcessingException("Exchange rate (fxRate) is required for non-MYR currencies")
        }

        val amount = request.amount.setScale(moneyScale, roundingMode)
        val amountMyr = amount.multiply(fxRate).setScale(moneyScale, roundingMode)

        val transaction = transactionRepository.save(
            Transaction(
                userId = userId,
                amount = amount,
                currency = request.currency,
                amountMyr = amountMyr,
                fxRate = fxRate,
                merchantId = merchantId,
                categoryId = request.categoryId,
                description = request.description,
                occurredAt = request.occurredAt,
                source = "receipt"
            )
        )

        receiptExtractionRepository.save(
            extraction.copy(
                status = "confirmed",
                transactionId = transaction.id
            )
        )

        return transaction.toResponse()
    }

    private suspend fun Transaction.toResponse(): TransactionResponse {
        val category = categoryId?.let { categoryRepository.findById(it) }
        val merchantName = merchantId?.let { merchantService.search(it.toString()).firstOrNull()?.name }
        
        return TransactionResponse(
            id = id ?: error("Transaction ID must not be null"),
            userId = userId,
            amount = amount.toPlainString(),
            currency = currency,
            amountMyr = amountMyr.toPlainString(),
            fxRate = fxRate.toPlainString(),
            merchantId = merchantId,
            merchantName = merchantName,
            categoryId = categoryId,
            categoryName = category?.name,
            categoryIcon = category?.icon,
            categoryColor = category?.color,
            description = description,
            source = source,
            occurredAt = occurredAt,
            createdAt = createdAt
        )
    }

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
          "tax": number or null,
          "total": number,
          "paymentMethod": "cash" or "card" or "ewallet" or "unknown",
          "confidence": "high" or "medium" or "low"
        }

        Rules:
        - currency defaults to MYR if the receipt appears Malaysian
        - total is mandatory — infer from subtotal + tax if not stated explicitly
        - If a field cannot be determined, use null
        - low confidence is always better than invented data
        - Return ONLY the JSON object. No other text.
        """
    }

    data class OcrResponse(val text: String, val confidence: String)
    data class AnthropicResponse(val content: List<AnthropicContent>)
    data class AnthropicContent(val text: String)
}

class ReceiptProcessingException(message: String) : RuntimeException(message)
