package com.duit.merchant

import jakarta.validation.constraints.NotNull
import java.time.Instant
import java.util.UUID

data class UserMerchantCategoryPreference(
    val userId: UUID,
    val merchantId: UUID,
    val categoryId: UUID,
    val source: UserMerchantCategoryPreferenceSource,
    val createdAt: Instant,
    val updatedAt: Instant
)

enum class UserMerchantCategoryPreferenceSource {
    TRANSACTION_CREATE,
    TRANSACTION_EDIT,
    RECEIPT_REVIEW,
    STATEMENT_REVIEW,
    GMAIL_REVIEW,
    EXPLICIT_API
}

data class UpsertMerchantCategoryPreferenceRequest(
    @field:NotNull
    val categoryId: UUID
)

data class MerchantCategoryPreferenceResponse(
    val merchantId: UUID,
    val categoryId: UUID,
    val source: UserMerchantCategoryPreferenceSource,
    val createdAt: Instant,
    val updatedAt: Instant
)

fun UserMerchantCategoryPreference.toResponse() = MerchantCategoryPreferenceResponse(
    merchantId = merchantId,
    categoryId = categoryId,
    source = source,
    createdAt = createdAt,
    updatedAt = updatedAt
)

class MerchantNotFoundException(message: String) : RuntimeException(message)
class MerchantCategoryNotFoundException(message: String) : RuntimeException(message)
class InvalidMerchantNameException : RuntimeException()
