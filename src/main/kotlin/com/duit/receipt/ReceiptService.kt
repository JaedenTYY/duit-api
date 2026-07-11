package com.duit.receipt

import com.duit.anomaly.AnomalyDetectionService
import com.duit.merchant.MerchantService
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionRepository
import com.duit.transaction.TransactionResponse
import com.duit.category.CategoryRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.awaitSingleOrNull
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

@Service
class ReceiptService(
    private val ocrService: OcrService,
    private val aiExtractionService: AiExtractionService,
    private val receiptExtractionRepository: ReceiptExtractionRepository,
    private val receiptItemRepository: ReceiptItemRepository,
    private val merchantService: MerchantService,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val objectMapper: ObjectMapper,
    private val categorisationService: com.duit.merchant.MerchantCategorisationService,
    private val anomalyDetectionService: AnomalyDetectionService,
    @Value("\${receipt.max-image-bytes:10485760}") private val maxImageBytes: Int = 10 * 1024 * 1024,
    @Value("\${receipt.allowed-content-types:image/jpeg,image/png,image/webp,image/heic,image/heif}") allowedContentTypes: String = "image/jpeg,image/png,image/webp,image/heic,image/heif"
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(ReceiptService::class.java)
    private val allowedContentTypeSet = allowedContentTypes.split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .toSet()

    private val moneyScale = 4
    private val rateScale = 6
    private val roundingMode = RoundingMode.HALF_UP

    suspend fun processReceipt(userId: UUID, imageBytes: ByteArray, contentType: String): ReceiptExtractionResponse {
        validateReceiptImage(imageBytes, contentType)

        if (aiExtractionService.isMockMode()) {
            return mockReceiptExtraction(userId, imageBytes, contentType)
        }

        // STEP 1: OCR
        val ocrResult = ocrService.performOcr(imageBytes, contentType)
        if (ocrResult.confidence < 0.5) {
            logger.warn("Low OCR confidence from {}: {}", ocrResult.provider, ocrResult.confidence)
        }

        // STEP 2: AI Extraction
        val extractedData = aiExtractionService.extract(ocrResult.text, ocrResult.confidence)

        // STEP 3: Persist
        val extraction = receiptExtractionRepository.save(
            ReceiptExtraction(
                userId = userId,
                rawOcrText = "",
                extractedData = io.r2dbc.postgresql.codec.Json.of(objectMapper.writeValueAsString(extractedData)),
                confidence = extractedData.confidence,
                status = "pending"
            )
        )
        val extractionId = extraction.id ?: error("Extraction ID null after save")
        persistReceiptItems(extractionId, extractedData)

        val categorisation = extractedData.merchantName?.let { categorisationService.categorise(it) }

        return ReceiptExtractionResponse(
            extractionId = extractionId,
            extractedData = extractedData,
            rawOcrText = "",
            confidence = extractedData.confidence,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.let {
                when (it.confidence) {
                    com.duit.merchant.ConfidenceLevel.HIGH -> "Auto-categorised with high confidence"
                    com.duit.merchant.ConfidenceLevel.MEDIUM -> "Suggested category based on similar merchants"
                    com.duit.merchant.ConfidenceLevel.LOW -> "Low confidence, please select a category manually"
                }
            }
        )
    }

    @Transactional
    suspend fun confirmExtraction(userId: UUID, request: ConfirmExtractionRequest): TransactionResponse {
        val extraction = receiptExtractionRepository.findByIdAndUserId(request.extractionId, userId)
            ?: throw ReceiptProcessingException("Extraction not found")

        if (extraction.status != "pending") {
            throw ReceiptProcessingException("Extraction already processed")
        }

        val categorisation = request.merchantName?.let { categorisationService.categorise(it) }
        val merchantId = request.merchantName?.let { merchantService.findOrCreate(it).id }
        
        val fxRate = when {
            request.currency == "MYR" -> BigDecimal.ONE.setScale(rateScale, roundingMode)
            request.fxRate != null -> request.fxRate.setScale(rateScale, roundingMode)
            else -> throw ReceiptProcessingException("Exchange rate (fxRate) is required for non-MYR currencies")
        }

        val amount = request.amount.setScale(moneyScale, roundingMode)
        val amountMyr = amount.multiply(fxRate).setScale(moneyScale, roundingMode)

        // Use categorisation if categoryId is not provided
        val finalCategoryId = request.categoryId ?: if (categorisation?.confidence == com.duit.merchant.ConfidenceLevel.HIGH) categorisation.categoryId else null

        val transaction = transactionRepository.save(
            Transaction(
                userId = userId,
                amount = amount,
                currency = request.currency,
                amountMyr = amountMyr,
                fxRate = fxRate,
                merchantId = merchantId,
                categoryId = finalCategoryId,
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
        val receiptItems = receiptItemRepository
            .findByReceiptExtractionIdOrderByCreatedAtAsc(requireNotNull(extraction.id))
            .toList()
        receiptItemRepository.saveAll(
            receiptItems.map { it.copy(transactionId = transaction.id) }
        ).toList()

        anomalyDetectionService.processTransaction(transaction)
        return transaction.toResponse(categorisation)
    }

    private suspend fun Transaction.toResponse(categorisation: com.duit.merchant.CategorisationResult? = null): TransactionResponse {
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
            createdAt = createdAt,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.let {
                when (it.confidence) {
                    com.duit.merchant.ConfidenceLevel.HIGH -> "Auto-categorised with high confidence"
                    com.duit.merchant.ConfidenceLevel.MEDIUM -> "Suggested category based on similar merchants"
                    com.duit.merchant.ConfidenceLevel.LOW -> "Low confidence, please select a category manually"
                }
            }
        )
    }

    private suspend fun mockReceiptExtraction(
        userId: UUID,
        imageBytes: ByteArray,
        contentType: String
    ): ReceiptExtractionResponse {
        logger.warn(
            "Mock receipt extraction is enabled; using mock receipt data for userId={}, contentType={}, bytes={}",
            userId,
            contentType,
            imageBytes.size
        )

        val extractedData = aiExtractionService.extract(MockAiExtractionProvider.MOCK_RECEIPT_TEXT, 0.99)

        val extraction = receiptExtractionRepository.save(
            ReceiptExtraction(
                userId = userId,
                rawOcrText = "",
                extractedData = io.r2dbc.postgresql.codec.Json.of(objectMapper.writeValueAsString(extractedData)),
                confidence = extractedData.confidence,
                status = "pending"
            )
        )
        val extractionId = extraction.id ?: error("Extraction ID null after save")
        persistReceiptItems(extractionId, extractedData)

        val categorisation = extractedData.merchantName?.let { categorisationService.categorise(it) }

        return ReceiptExtractionResponse(
            extractionId = extractionId,
            extractedData = extractedData,
            rawOcrText = "",
            confidence = extractedData.confidence,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.let {
                when (it.confidence) {
                    com.duit.merchant.ConfidenceLevel.HIGH -> "Auto-categorised with high confidence"
                    com.duit.merchant.ConfidenceLevel.MEDIUM -> "Suggested category based on similar merchants"
                    com.duit.merchant.ConfidenceLevel.LOW -> "Low confidence, please select a category manually"
                }
            }
        )
    }

    private suspend fun persistReceiptItems(extractionId: UUID, extractedData: ExtractedReceiptData) {
        receiptItemRepository.saveAll(
            extractedData.lineItems.map { item ->
                val quantity = item.qty.setScale(moneyScale, roundingMode)
                val unitPrice = item.unitPrice.setScale(moneyScale, roundingMode)
                ReceiptItem(
                    receiptExtractionId = extractionId,
                    name = item.name.trim(),
                    quantity = quantity,
                    unitPrice = unitPrice,
                    lineTotal = quantity.multiply(unitPrice).setScale(moneyScale, roundingMode)
                )
            }
        ).toList()
    }

    private fun validateReceiptImage(imageBytes: ByteArray, contentType: String) {
        if (imageBytes.isEmpty()) {
            throw ReceiptProcessingException("Receipt image must not be empty")
        }
        if (imageBytes.size > maxImageBytes) {
            throw ReceiptProcessingException("Receipt image must not exceed $maxImageBytes bytes")
        }
        val normalizedContentType = contentType.substringBefore(';').trim().lowercase()
        if (normalizedContentType !in allowedContentTypeSet) {
            throw ReceiptProcessingException("Unsupported receipt image type '$normalizedContentType'")
        }
    }

}

class ReceiptProcessingException(message: String) : RuntimeException(message)
