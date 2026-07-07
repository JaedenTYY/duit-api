package com.duit.receipt

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class ReceiptExtractionResponse(
    val extractionId: UUID,
    val extractedData: ParsedReceipt,
    val rawOcrText: String,
    val confidence: String
)

data class ConfirmExtractionRequest(
    val extractionId: UUID,
    @field:NotNull val amount: BigDecimal,
    @field:NotBlank val currency: String,
    val categoryId: UUID?,
    val description: String?,
    @field:NotNull val occurredAt: Instant,
    val fxRate: BigDecimal?,
    val merchantName: String?,
    val isBusiness: Boolean = false,
    val businessPurpose: String? = null
)
