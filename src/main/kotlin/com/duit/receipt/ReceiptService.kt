package com.duit.receipt

import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.userFacingMessage
import com.duit.transaction.TransactionResponse
import com.duit.transaction.TransactionService
import com.duit.category.CategoryService
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.dao.DataIntegrityViolationException
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.privacy.DeletionGuard
import com.duit.financial.FinancialDecimalPolicy
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono

@Service
class ReceiptService(
    private val ocrService: OcrService,
    private val aiExtractionService: AiExtractionService,
    private val receiptExtractionRepository: ReceiptExtractionRepository,
    private val receiptPersistenceService: ReceiptPersistenceService,
    private val receiptIntegrityRepository: ReceiptIntegrityRepository,
    private val categoryService: CategoryService,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val transactionService: TransactionService,
    private val deletionGuard: DeletionGuard,
    private val consents: ConsentService,
    @Value("\${receipt.max-image-bytes:10485760}") private val maxImageBytes: Int = 10 * 1024 * 1024,
    @Value("\${receipt.allowed-content-types:image/jpeg,image/png,image/webp}") allowedContentTypes: String = "image/jpeg,image/png,image/webp"
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(ReceiptService::class.java)
    private val allowedContentTypeSet = allowedContentTypes.split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .toSet()

    fun lockReceiptForSplit(owner: UUID, extractionId: UUID) =
        mono { receiptExtractionRepository.findByIdAndUserIdForUpdate(extractionId, owner) }

    fun lockTransactionReceiptForSplit(owner: UUID, transactionId: UUID) = mono {
        receiptExtractionRepository.findByTransactionIdAndUserId(transactionId, owner)?.id
            ?.let { receiptExtractionRepository.findByIdAndUserIdForUpdate(it, owner) }
    }

    fun receiptItemsForSplit(extractionId: UUID) = receiptPersistenceService.receiptItems(extractionId)

    suspend fun processReceipt(userId: UUID, imageBytes: ByteArray, contentType: String): ReceiptExtractionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        validateReceiptImage(imageBytes, contentType)
        val imageHash = imageHash(imageBytes)

        val extractedData = com.duit.provider.providerBudget(95) {
        // STEP 1: OCR. The photo itself leaves Duit here.
        consents.require(userId, ConsentPurpose.receipt_scan).awaitSingleOrNull()
        val ocrResult = ocrService.performOcr(imageBytes, contentType)
        if (ocrResult.confidence < 0.5) {
            logger.warn("Low OCR confidence from {}: {}", ocrResult.provider, ocrResult.confidence)
        }

        // STEP 2: AI Extraction. Only the text read from the photo is sent, and only if permission still stands.
        consents.require(userId, ConsentPurpose.receipt_scan).awaitSingleOrNull()
        aiExtractionService.extract(ocrResult.text, ocrResult.confidence)
        }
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
            suggestedCategoryName = categorisation?.categoryId?.let { categoryService.findById(it)?.name },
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
                return try {
                    transactionService.getTransactionForSourceReference(userId, transactionId, occurredAt)
                } catch (_: com.duit.transaction.TransactionNotFoundException) {
                    throw ReceiptConflictException()
                }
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

        deletionGuard.ensureActiveSuspend(userId)
        val transaction = transactionService.createReceiptTransaction(
            userId = userId,
            amount = request.amount,
            currency = request.currency,
            merchantName = request.merchantName,
            categoryId = request.categoryId,
            description = request.description,
            occurredAt = request.occurredAt,
            fxRate = request.fxRate,
            rememberMerchantCategory = request.rememberMerchantCategory
        )

        val transactionId = transaction.id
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

        return transaction
    }

    /** Records a split bill's receipt as the owner's expense, dated by the receipt when it has a usable date. */
    suspend fun confirmForSplit(
        owner: UUID,
        receipt: ReceiptExtraction,
        merchantName: String?,
        amount: BigDecimal,
        currency: String,
        scannedAt: Instant,
        fxRate: String?
    ): TransactionResponse = confirmExtraction(
        owner,
        ConfirmExtractionRequest(
            extractionId = requireNotNull(receipt.id),
            amount = amount.toPlainString(),
            currency = currency,
            categoryId = null,
            description = null,
            occurredAt = receiptPersistenceService.receiptDate(receipt)
                ?.atTime(12, 0)?.atZone(MALAYSIA)?.toInstant()
                ?.takeIf { it <= scannedAt } ?: scannedAt,
            fxRate = fxRate,
            merchantName = merchantName
        )
    )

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

    private companion object {
        val MALAYSIA: ZoneId = ZoneId.of("Asia/Kuala_Lumpur")
    }
}

class ReceiptProcessingException(
    message: String,
    val safePublicMessage: String? = null
) : RuntimeException(message)
