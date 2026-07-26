package com.duit.receipt

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class ExtractedReceiptData(
    val merchantName: String?,
    val merchantCategoryHint: String?,
    val date: String?,
    val currency: String,
    val lineItems: List<LineItem>,
    val subtotal: BigDecimal?,
    val serviceCharge: BigDecimal? = null,
    val tax: BigDecimal?,
    val discountAmount: BigDecimal? = null,
    val total: BigDecimal,
    val paymentMethod: String,
    val confidence: String,
    val fieldsNeedingReview: List<String> = emptyList()
)

data class LineItem(val name: String, val qty: BigDecimal, val unitPrice: BigDecimal)

data class ReceiptExtractionResponse(
    val extractionId: UUID,
    val extractedData: ExtractedReceiptData,
    val rawOcrText: String,
    val confidence: String,
    val suggestedCategoryId: UUID? = null,
    val suggestedCategoryName: String? = null,
    val similarityScore: Double? = null,
    val categorisationConfidence: String? = null,
    val categorisationMessage: String? = null
)

data class ConfirmExtractionRequest(
    val extractionId: UUID,
    @field:NotNull val amount: BigDecimal,
    @field:NotBlank val currency: String,
    val categoryId: UUID?,
    val description: String?,
    @field:NotNull val occurredAt: Instant,
    val fxRate: BigDecimal?,
    @field:Size(max = 255, message = "Merchant name is too long")
    val merchantName: String?,
    val rememberMerchantCategory: Boolean = false
)
