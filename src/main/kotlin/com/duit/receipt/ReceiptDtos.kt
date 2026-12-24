package com.duit.receipt

import com.duit.financial.StrictDecimalStringDeserializer
import com.duit.financial.FinancialDecimalPolicy
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.media.Schema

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

data class LineItemResponse(
    val name: String,
    val qty: String,
    val unitPrice: String,
    val lineTotal: String
)

data class ExtractedReceiptDataResponse(
    val merchantName: String?,
    val merchantCategoryHint: String?,
    val date: String?,
    val currency: String,
    val lineItems: List<LineItemResponse>,
    val subtotal: String?,
    val serviceCharge: String?,
    val tax: String?,
    val discountAmount: String?,
    val total: String,
    val paymentMethod: String,
    val confidence: String,
    val fieldsNeedingReview: List<String>
)

data class ReceiptExtractionResponse(
    val extractionId: UUID,
    val extractedData: ExtractedReceiptDataResponse,
    val rawOcrText: String,
    val confidence: String,
    val duplicateImageWarning: Boolean = false,
    val suggestedCategoryId: UUID? = null,
    val suggestedCategoryName: String? = null,
    val similarityScore: Double? = null,
    val categorisationConfidence: String? = null,
    val categorisationMessage: String? = null
)

data class ReceiptItemDraft(
    val name: String,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val lineTotal: BigDecimal
)

data class ConfirmExtractionRequest(
    val extractionId: UUID,
    @field:NotBlank
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "User-confirmed positive receipt total as a plain decimal string; maximum scale 4.", example = "12.3400")
    val amount: String,
    @field:NotBlank
    @field:Schema(description = "ISO 4217 code of any currency in use, such as MYR or THB.", example = "MYR")
    val currency: String,
    val categoryId: UUID?,
    val description: String?,
    @field:NotNull val occurredAt: Instant,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "Positive plain decimal string in MYR per source-currency unit; maximum scale 6.", example = "3.456789")
    val fxRate: String?,
    @field:Size(max = 255, message = "Merchant name is too long")
    val merchantName: String?,
    val rememberMerchantCategory: Boolean = false
)

fun ExtractedReceiptData.toResponse() = ExtractedReceiptDataResponse(
    merchantName = merchantName,
    merchantCategoryHint = merchantCategoryHint,
    date = date,
    currency = currency,
    lineItems = lineItems.map { item ->
        LineItemResponse(
            name = item.name,
            qty = item.qty.toPlainString(),
            unitPrice = item.unitPrice.toPlainString(),
            lineTotal = FinancialDecimalPolicy.multiplyAmounts(
                item.qty,
                item.unitPrice,
                "lineItems.lineTotal"
            ).toPlainString()
        )
    },
    subtotal = subtotal?.toPlainString(),
    serviceCharge = serviceCharge?.toPlainString(),
    tax = tax?.toPlainString(),
    discountAmount = discountAmount?.toPlainString(),
    total = total.toPlainString(),
    paymentMethod = paymentMethod,
    confidence = confidence,
    fieldsNeedingReview = fieldsNeedingReview
)
