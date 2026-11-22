package com.duit.merchant

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class GlobalMerchantCategorisationService(
    private val embeddingService: EmbeddingService,
    private val similarityRepository: MerchantSimilarityRepository
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // Thresholds
    private val HIGH_CONFIDENCE_THRESHOLD = 0.85
    private val MEDIUM_CONFIDENCE_THRESHOLD = 0.70

    suspend fun categorise(
        merchantName: String,
        excludedMerchantId: UUID? = null
    ): CategorisationResult {
        val embedding = try {
            embeddingService.getEmbedding(merchantName)
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            logger.warn("Merchant semantic categorisation unavailable")
            return CategorisationResult.none(merchantName)
        }

        val nearest = similarityRepository.findNearestCategorisedMerchant(
            embedding = embedding,
            excludedMerchantId = excludedMerchantId
        )
        
        if (nearest == null) {
            return CategorisationResult.none(merchantName)
        }

        val confidence = when {
            nearest.similarity >= HIGH_CONFIDENCE_THRESHOLD -> ConfidenceLevel.HIGH
            nearest.similarity >= MEDIUM_CONFIDENCE_THRESHOLD -> ConfidenceLevel.MEDIUM
            else -> ConfidenceLevel.LOW
        }

        return CategorisationResult(
            merchantId = nearest.id,
            merchantName = nearest.name,
            categoryId = nearest.categoryId,
            source = CategorisationSource.SEMANTIC_SIMILARITY,
            personalised = false,
            similarityScore = nearest.similarity,
            confidence = confidence
        )
    }
}
