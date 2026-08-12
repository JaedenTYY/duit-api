package com.duit.receipt

import com.duit.anomaly.AnomalyDetectionService
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.userFacingMessage
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionRepository
import com.duit.transaction.TransactionResponse
import com.duit.category.CategoryRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.dao.DataIntegrityViolationException
import java.security.MessageDigest
import java.util.UUID
import com.duit.privacy.DeletionGuard
import com.duit.financial.FinancialDecimalPolicy

@Service
class ReceiptService(
    private val ocrService: OcrService,
    private val aiExtractionService: AiExtractionService,
    private val receiptExtractionRepository: ReceiptExtractionRepository,
    private val receiptPersistenceService: ReceiptPersistenceService,
    private val receiptIntegrityRepository: ReceiptIntegrityRepository,
    private val merchantService: MerchantService,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val preferenceService: UserMerchantCategoryPreferenceService,
    private val anomalyDetectionService: AnomalyDetectionService,
    private val deletionGuard: DeletionGuard,
    @Value("\${receipt.max-image-bytes:10485760}") private val maxImageBytes: Int = 10 * 1024 * 1024,
    @Value("\${receipt.allowed-content-types:image/jpeg,image/png,image/webp}") allowedContentTypes: String = "image/jpeg,image/png,image/webp"
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(ReceiptService::class.java)
    private val allowedContentTypeSet = allowedContentTypes.split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .toSet()

    suspend fun processReceipt(userId: UUID, imageBytes: ByteArray, contentType: String): ReceiptExtractionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        validateReceiptImage(imageBytes, contentType)
        val imageHash = imageHash(imageBytes)

        if (aiExtractionService.isMockMode()) {
            return mockReceiptExtraction(userId, imageBytes, contentType, imageHash)
        }

        // STEP 1: OCR
        val ocrResult = ocrService.performOcr(imageBytes, contentType)
        if (ocrResult.confidence < 0.5) {
            logger.warn("Low OCR confidence from {}: {}", ocrResult.provider, ocrResult.confidence)
        }

        // STEP 2: AI Extraction
        val extractedData = aiExtractionService.extract(ocrResult.text, ocrResult.confidence)
        val receiptItems = validateReceiptItems(extractedData)

        // STEP 3: Persist
        deletionGuard.ensureActiveSuspend(userId)
        val extraction = receiptPersistenceService.persist(userId, imageHash, extractedData, receiptItems)
        val extractionId = extraction.id ?: error("Extraction ID null after save")
        val duplicateImageWarning = receiptExtractionRepository.countByUserIdAndImageHash(userId, imageHash) > 1

        val categorisation = extractedData.merchantName?.let {
            categoryResolutionService.resolveByMerchantName(
                userId,
                it,
                SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
            )
        }

        return ReceiptExtractionResponse(
            extractionId = extractionId,
            extractedData = extractedData.toResponse(),
            rawOcrText = "",
            confidence = extractedData.confidence,
            duplicateImageWarning = duplicateImageWarning,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.userFacingMessage()
        )
    }

    @Transactional
    suspend fun confirmExtraction(userId: UUID, request: ConfirmExtractionRequest): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val extraction = receiptExtractionRepository.findByIdAndUserIdForUpdate(request.extractionId, userId)
            ?: throw ReceiptProcessingException("Extraction not found")

        when (extraction.status) {
            "confirmed" -> {
                val transactionId = extraction.transactionId ?: throw ReceiptConflictException()
                val occurredAt = extraction.transactionOccurredAt ?: throw ReceiptConflictException()
                val transaction = transactionRepository.findByIdAndOccurredAtAndUserId(transactionId, occurredAt, userId)
                    ?: throw ReceiptConflictException()
                return transaction.toResponse()
            }
            "transaction_deleted", "discarded" -> throw ReceiptConflictException()
            "pending" -> Unit
            else -> throw ReceiptConflictException()
        }

        extraction.imageHash?.let { hash ->
            if (receiptIntegrityRepository.findOtherTerminalByImageForUpdate(
                    userId,
                    hash,
                    requireNotNull(extraction.id)
                ) != null
            ) throw ReceiptConflictException()
        }

        request.categoryId?.let { preferenceService.requireCategory(it) }
        val merchantLookup = request.merchantName?.let {
            merchantService.findOrCreate(
                userId,
                it,
                if (request.categoryId == null) {
                    SemanticCallMode.INTERACTIVE
                } else {
                    SemanticCallMode.NO_PROVIDER_CALL
                }
            )
        }
        val merchant = merchantLookup?.merchant
        val categorisation = merchant?.takeIf { request.categoryId == null }?.let {
            merchantLookup.semanticCategorisation
                ?: categoryResolutionService.resolveForMerchant(
                    userId,
                    it,
                    SemanticCallMode.INTERACTIVE
                )
        }
        val merchantId = merchant?.id
        
        val conversion = FinancialDecimalPolicy.conversion(request.amount, request.currency, request.fxRate)

        // Use categorisation if categoryId is not provided
        val finalCategoryId = request.categoryId ?: categorisation?.categoryId?.takeIf {
            categorisation.isAutomaticCategory()
        }

        deletionGuard.ensureActiveSuspend(userId)
        val transaction = transactionRepository.save(
            Transaction(
                userId = userId,
                amount = conversion.amount,
                currency = conversion.currency.name,
                amountMyr = conversion.amountMyr,
                fxRate = conversion.fxRate,
                merchantId = merchantId,
                categoryId = finalCategoryId,
                description = request.description,
                occurredAt = request.occurredAt,
                source = "receipt"
            )
        )

        if (request.rememberMerchantCategory && merchant?.id != null && finalCategoryId != null) {
            preferenceService.upsert(
                userId = userId,
                merchantId = merchant.id,
                categoryId = finalCategoryId,
                source = UserMerchantCategoryPreferenceSource.RECEIPT_REVIEW
            )
        }

        val transactionId = requireNotNull(transaction.id)
        val extractionId = requireNotNull(extraction.id)
        try {
            receiptIntegrityRepository.markConfirmed(
                extractionId,
                userId,
                transactionId,
                transaction.occurredAt
            )
        } catch (_: DataIntegrityViolationException) {
            throw ReceiptConflictException()
        }
        receiptIntegrityRepository.linkItems(extractionId, transactionId, transaction.occurredAt)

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
            version = version,
            createdAt = createdAt,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.userFacingMessage()
        )
    }

    private suspend fun mockReceiptExtraction(
        userId: UUID,
        imageBytes: ByteArray,
        contentType: String,
        imageHash: String
    ): ReceiptExtractionResponse {
        logger.warn(
            "Mock receipt extraction is enabled; using mock receipt data contentType={}, bytes={}",
            contentType,
            imageBytes.size
        )

        val extractedData = aiExtractionService.extract(MockAiExtractionProvider.MOCK_RECEIPT_TEXT, 0.99)
        val receiptItems = validateReceiptItems(extractedData)

        deletionGuard.ensureActiveSuspend(userId)
        val extraction = receiptPersistenceService.persist(userId, imageHash, extractedData, receiptItems)
        val extractionId = extraction.id ?: error("Extraction ID null after save")
        val duplicateImageWarning = receiptExtractionRepository.countByUserIdAndImageHash(userId, imageHash) > 1

        val categorisation = extractedData.merchantName?.let {
            categoryResolutionService.resolveByMerchantName(
                userId,
                it,
                SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
            )
        }

        return ReceiptExtractionResponse(
            extractionId = extractionId,
            extractedData = extractedData.toResponse(),
            rawOcrText = "",
            confidence = extractedData.confidence,
            duplicateImageWarning = duplicateImageWarning,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.userFacingMessage()
        )
    }

    private fun validateReceiptItems(extractedData: ExtractedReceiptData): List<ReceiptItemDraft> =
        try {
            extractedData.lineItems.mapIndexed { index, item ->
                val quantity = FinancialDecimalPolicy.validateQuantity(item.qty, "lineItems[$index].qty")
                val unitPrice = FinancialDecimalPolicy.validateNonNegativeAmount(
                    item.unitPrice,
                    "lineItems[$index].unitPrice"
                )
                ReceiptItemDraft(
                    name = item.name.trim(),
                    quantity = quantity,
                    unitPrice = unitPrice,
                    lineTotal = FinancialDecimalPolicy.multiplyAmounts(
                        quantity,
                        unitPrice,
                        "lineItems[$index].lineTotal"
                    )
                )
            }
        } catch (error: com.duit.financial.FinancialValidationException) {
            throw ReceiptProcessingException(
                message = "Receipt extraction financial field ${error.field} is invalid: ${error.reason}",
                safePublicMessage = "Receipt financial values require review before confirmation"
            )
        }

    private fun imageHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun validateReceiptImage(imageBytes: ByteArray, contentType: String) {
        if (imageBytes.isEmpty()) {
            throw ReceiptProcessingException(
                message = "Receipt image must not be empty",
                safePublicMessage = "Receipt image must not be empty"
            )
        }
        if (imageBytes.size > maxImageBytes) {
            val message = "Receipt image must not exceed $maxImageBytes bytes"
            throw ReceiptProcessingException(message = message, safePublicMessage = message)
        }
        val normalizedContentType = contentType.substringBefore(';').trim().lowercase()
        if (normalizedContentType !in allowedContentTypeSet) {
            val message =
                "Unsupported receipt image type '$normalizedContentType'. Use JPEG, PNG, or WebP."
            throw ReceiptProcessingException(message = message, safePublicMessage = message)
        }
        if (!hasSupportedImageSignature(imageBytes, normalizedContentType)) {
            val message =
                "Receipt image data is invalid. Retake the photo or export it as JPEG, PNG, or WebP."
            throw ReceiptProcessingException(message = message, safePublicMessage = message)
        }
    }

    private fun hasSupportedImageSignature(imageBytes: ByteArray, contentType: String): Boolean =
        when (contentType) {
            "image/jpeg" -> imageBytes.size >= 3 &&
                imageBytes[0] == 0xFF.toByte() &&
                imageBytes[1] == 0xD8.toByte() &&
                imageBytes[2] == 0xFF.toByte()
            "image/png" -> imageBytes.size >= 8 &&
                imageBytes[0] == 0x89.toByte() &&
                imageBytes[1] == 0x50.toByte() &&
                imageBytes[2] == 0x4E.toByte() &&
                imageBytes[3] == 0x47.toByte() &&
                imageBytes[4] == 0x0D.toByte() &&
                imageBytes[5] == 0x0A.toByte() &&
                imageBytes[6] == 0x1A.toByte() &&
                imageBytes[7] == 0x0A.toByte()
            "image/webp" -> imageBytes.size >= 12 &&
                imageBytes[0] == 0x52.toByte() &&
                imageBytes[1] == 0x49.toByte() &&
                imageBytes[2] == 0x46.toByte() &&
                imageBytes[3] == 0x46.toByte() &&
                imageBytes[8] == 0x57.toByte() &&
                imageBytes[9] == 0x45.toByte() &&
                imageBytes[10] == 0x42.toByte() &&
                imageBytes[11] == 0x50.toByte()
            else -> false
        }

}

class ReceiptProcessingException(
    message: String,
    val safePublicMessage: String? = null
) : RuntimeException(message)
