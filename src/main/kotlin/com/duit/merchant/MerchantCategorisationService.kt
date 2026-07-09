package com.duit.merchant

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

@Service
class MerchantCategorisationService(
    private val embeddingService: EmbeddingService,
    private val similarityRepository: MerchantSimilarityRepository
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // Thresholds
    private val HIGH_CONFIDENCE_THRESHOLD = 0.85
    private val MEDIUM_CONFIDENCE_THRESHOLD = 0.70

    suspend fun categorise(merchantName: String): CategorisationResult {
        val embedding = try {
            embeddingService.getEmbedding(merchantName)
        } catch (e: Exception) {
            logger.error("Failed to generate embedding for $merchantName", e)
            return CategorisationResult(
                merchantId = null,
                merchantName = merchantName,
                categoryId = null,
                similarityScore = 0.0,
                confidence = ConfidenceLevel.LOW
            )
        }

        val nearest = similarityRepository.findNearestMerchant(embedding)
        
        if (nearest == null) {
            return CategorisationResult(
                merchantId = null,
                merchantName = merchantName,
                categoryId = null,
                similarityScore = 0.0,
                confidence = ConfidenceLevel.LOW
            )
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
            similarityScore = nearest.similarity,
            confidence = confidence
        )
    }
}
