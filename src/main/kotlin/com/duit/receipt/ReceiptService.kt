package com.duit.receipt

import com.duit.merchant.MerchantService
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionRepository
import com.duit.transaction.TransactionResponse
import com.duit.category.CategoryRepository
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.flow.map
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import io.r2dbc.postgresql.codec.Json
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

import com.duit.receipt.ocr.ExpenseOcrService

@Service
class ReceiptService(
    private val receiptExtractionRepository: ReceiptExtractionRepository,
    private val merchantService: MerchantService,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val objectMapper: ObjectMapper,
    private val expenseOcrService: ExpenseOcrService
) {

    private val moneyScale = 4
    private val rateScale = 6
    private val roundingMode = RoundingMode.HALF_UP

    @Transactional
    suspend fun processReceipt(userId: UUID, imageBytes: ByteArray, contentType: String): ReceiptExtractionResponse {
        val (parsedReceipt, rawText) = try {
            expenseOcrService.parse(imageBytes)
        } catch (e: Exception) {
            e.printStackTrace()
            throw ReceiptProcessingException("OCR extraction failed: ${e.message}")
        }
        
        val confidence = expenseOcrService.computeConfidence(parsedReceipt).toString()

        // STEP 2: Persist
        val extraction = try {
            receiptExtractionRepository.save(
                ReceiptExtraction(
                    userId = userId,
                    rawOcrText = rawText,
                    extractedData = Json.of(objectMapper.writeValueAsString(parsedReceipt)),
                    confidence = confidence,
                    status = "pending"
                )
            )
        } catch (e: Exception) {
            e.printStackTrace()
            throw ReceiptProcessingException("Database error during save: ${e.message}")
        }

        return ReceiptExtractionResponse(
            extractionId = extraction.id ?: error("Extraction ID null after save"),
            extractedData = parsedReceipt,
            rawOcrText = rawText,
            confidence = confidence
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
                source = "receipt",
                isBusiness = request.isBusiness,
                businessPurpose = request.businessPurpose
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
            createdAt = createdAt,
            isBusiness = isBusiness,
            businessPurpose = businessPurpose
        )
    }

    fun getPendingExtractions(userId: UUID): kotlinx.coroutines.flow.Flow<ReceiptExtractionResponse> {
        return receiptExtractionRepository.findByUserIdAndStatusOrderByCreatedAtDesc(userId, "pending")
            .map { extraction ->
                val parsed: ParsedReceipt = objectMapper.readValue(extraction.extractedData.asString())
                ReceiptExtractionResponse(
                    extractionId = extraction.id ?: error("Missing ID"),
                    extractedData = parsed,
                    rawOcrText = extraction.rawOcrText,
                    confidence = extraction.confidence
                )
            }
    }

}

class ReceiptProcessingException(message: String) : RuntimeException(message)
