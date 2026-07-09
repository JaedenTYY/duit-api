package com.duit.merchant

import java.util.UUID

data class CategorisationResult(
    val merchantId: UUID?,
    val merchantName: String,
    val categoryId: UUID?,
    val similarityScore: Double,
    val confidence: ConfidenceLevel
)

enum class ConfidenceLevel {
    HIGH, MEDIUM, LOW
}
