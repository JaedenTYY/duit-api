package com.duit.transaction

import jakarta.validation.constraints.*
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

// ── Request DTOs ────────────────────────────────────────────────────────────

data class CreateTransactionRequest(
    @field:NotNull(message = "Amount is required")
    @field:DecimalMin("0.0001", message = "Amount must be positive")
    val amount: BigDecimal,

    @field:NotBlank(message = "Currency is required")
    @field:Pattern(regexp = "^(MYR|SGD|IDR|USD|THB)$", message = "Unsupported currency")
    val currency: String,

    val categoryId: UUID?,

    @field:Size(max = 500, message = "Description is too long")
    val description: String?,

    @field:NotNull(message = "Occurred date is required")
    val occurredAt: Instant,

    val fxRate: BigDecimal?,

    @field:Size(max = 255, message = "Merchant name is too long")
    val merchantName: String?,

    val rememberMerchantCategory: Boolean = false
)

data class UpdateTransactionRequest(
    @field:DecimalMin("0.0001", message = "Amount must be positive")
    val amount: BigDecimal? = null,

    @field:Pattern(regexp = "^(MYR|SGD|IDR|USD|THB)$", message = "Unsupported currency")
    val currency: String? = null,

    val categoryId: UUID? = null,

    @field:Size(max = 500, message = "Description is too long")
    val description: String? = null,

    val occurredAt: Instant? = null,

    val fxRate: BigDecimal? = null,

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
    val createdAt: Instant,
    val suggestedCategoryId: UUID? = null,
    val suggestedCategoryName: String? = null,
    val similarityScore: Double? = null,
    val categorisationConfidence: String? = null,
    val categorisationMessage: String? = null
)

data class TransactionPageResponse(
    val transactions: List<TransactionResponse>,
    val nextCursor: String?,
    val nextCursorId: String?,
    val hasMore: Boolean
)

data class MonthlySummaryResponse(
    val totalSpend: String,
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
    val percentage: Double
)
