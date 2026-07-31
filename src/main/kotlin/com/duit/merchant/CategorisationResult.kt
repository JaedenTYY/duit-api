package com.duit.merchant

import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

data class CategorisationResult(
    val merchantId: UUID?,
    val merchantName: String,
    val categoryId: UUID?,
    val source: CategorisationSource,
    val personalised: Boolean,
    @get:Schema(nullable = true, types = ["number", "null"])
    val similarityScore: Double? = null,
    @get:Schema(nullable = true, types = ["string", "null"])
    val confidence: ConfidenceLevel? = null
) {
    init {
        require(source != CategorisationSource.NONE || categoryId == null) {
            "An empty categorisation result cannot contain a category"
        }
        require(source == CategorisationSource.SEMANTIC_SIMILARITY || similarityScore == null) {
            "Only semantic similarity results may contain a similarity score"
        }
        require(source != CategorisationSource.SEMANTIC_SIMILARITY || similarityScore != null) {
            "Semantic similarity results require their actual similarity score"
        }
    }

    fun isAutomaticCategory(): Boolean = categoryId != null && (
        source == CategorisationSource.USER_PREFERENCE ||
            source == CategorisationSource.SYSTEM_MERCHANT ||
            (source == CategorisationSource.SEMANTIC_SIMILARITY && confidence == ConfidenceLevel.HIGH)
        )

    companion object {
        fun none(merchantName: String) = CategorisationResult(
            merchantId = null,
            merchantName = merchantName,
            categoryId = null,
            source = CategorisationSource.NONE,
            personalised = false
        )
    }
}

enum class CategorisationSource {
    USER_PREFERENCE,
    SYSTEM_MERCHANT,
    SEMANTIC_SIMILARITY,
    NONE
}

enum class ConfidenceLevel {
    HIGH, MEDIUM, LOW
}

fun CategorisationResult.userFacingMessage(): String? = when (source) {
    CategorisationSource.USER_PREFERENCE -> "Using your saved category for this merchant"
    CategorisationSource.SYSTEM_MERCHANT -> "Using Duit's category baseline for this merchant"
    CategorisationSource.SEMANTIC_SIMILARITY -> when (confidence) {
        ConfidenceLevel.HIGH -> "Auto-categorised from similar merchants with high confidence"
        ConfidenceLevel.MEDIUM -> "Suggested category from similar merchants"
        ConfidenceLevel.LOW -> "Low-confidence similarity; choose a category manually"
        null -> null
    }
    CategorisationSource.NONE -> null
}
