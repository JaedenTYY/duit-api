package com.duit.transaction

import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.media.Schema

// ── Request DTOs ────────────────────────────────────────────────────────────

data class CreateTransactionRequest(
    @field:NotBlank(message = "Amount is required")
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(
        description = "Positive plain decimal string. Surrounding whitespace is normalized; maximum scale 4 and maximum 99999999.9999.",
        example = "12.3400"
    )
    val amount: String,

    @field:NotBlank(message = "Currency is required")
    @field:Schema(description = "ISO 4217 code of any currency in use, such as MYR or THB.", example = "MYR")
    val currency: String,

    val categoryId: UUID?,

    @field:Size(max = 500, message = "Description is too long")
    val description: String?,

    @field:NotNull(message = "Occurred date is required")
    val occurredAt: Instant,

    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(
        description = "Positive plain decimal string in MYR per source-currency unit; maximum scale 6 and maximum 9999.999999.",
        example = "3.456789"
    )
    val fxRate: String?,

    @field:Size(max = 255, message = "Merchant name is too long")
    val merchantName: String?,

    @field:Schema(defaultValue = "false", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val rememberMerchantCategory: Boolean = false
)

data class UpdateTransactionRequest(
    @field:NotNull(message = "Expected transaction version is required")
    @field:PositiveOrZero(message = "Expected transaction version must not be negative")
    val expectedVersion: Long? = null,

    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "Positive plain decimal string with maximum scale 4.", example = "12.3400")
    val amount: String? = null,

    @field:Schema(description = "ISO 4217 code of any currency in use, such as MYR or THB.", example = "MYR")
    val currency: String? = null,

    val categoryId: UUID? = null,

    @field:Size(max = 500, message = "Description is too long")
    @field:Schema(description = "When omitted or null, description is unchanged; null does not clear the existing value.", maxLength = 500)
    val description: String? = null,

    val occurredAt: Instant? = null,

    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "Positive plain decimal string with maximum scale 6.", example = "3.456789")
    val fxRate: String? = null,

    @field:Schema(defaultValue = "false", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val rememberMerchantCategory: Boolean = false
)

// ── Response DTOs ───────────────────────────────────────────────────────────

data class TransactionResponse(
    val id: UUID,
    val userId: UUID,
    val amount: String,
    val currency: String,
    val amountMyr: String,
    val fxRate: String,
    val merchantId: UUID?,
    val merchantName: String?,
    val categoryId: UUID?,
    val categoryName: String?,
    val categoryIcon: String?,
    val categoryColor: String?,
    val description: String?,
    val source: String,
    val occurredAt: Instant,
    val version: Long = 0,
    val createdAt: Instant,
    val suggestedCategoryId: UUID? = null,
    val suggestedCategoryName: String? = null,
    val similarityScore: Double? = null,
    val categorisationConfidence: String? = null,
    val categorisationMessage: String? = null,
    @field:Schema(
        description = "Your own part of amount, in the same currency: friends' shares of a bill you paid are left out.",
        requiredMode = Schema.RequiredMode.REQUIRED
    )
    val personalAmount: String = amount
)

data class TransactionPageResponse(
    val transactions: List<TransactionResponse>,
    val nextCursor: String?,
    val nextCursorId: String?,
    val hasMore: Boolean
)

data class MonthlySummaryResponse(
    // Your own spending: friends' shares of bills you paid are left out.
    val totalSpend: String,
    // Everything you paid, friends' shares included.
    val paidOut: String = totalSpend,
    val currency: String = "MYR",
    val transactionCount: Int,
    val byCategory: List<CategorySummary>
)

data class CategorySummary(
    val categoryId: UUID?,
    val categoryName: String,
    val categoryIcon: String?,
    val categoryColor: String?,
    val total: String,
    val count: Int,
    val percentage: String
)
