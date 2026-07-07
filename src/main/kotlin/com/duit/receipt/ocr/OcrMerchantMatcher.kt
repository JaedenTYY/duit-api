package com.duit.receipt.ocr

import com.duit.merchant.Merchant
import com.duit.merchant.MerchantRepository
import kotlinx.coroutines.flow.toList
import org.apache.commons.text.similarity.JaroWinklerDistance
import org.springframework.stereotype.Service

@Service
class OcrMerchantMatcher(
    private val merchantRepository: MerchantRepository
) {
    private val jaroWinkler = JaroWinklerDistance()

    suspend fun findBestMatch(ocrMerchantName: String): Merchant? {
        val allMerchants = merchantRepository.findAll().toList()
        if (allMerchants.isEmpty() || ocrMerchantName.isBlank()) return null

        var bestMatch: Merchant? = null
        var highestScore = 0.0

        for (merchant in allMerchants) {
            // Check exact matches (e.g., canonical name or exact name)
            if (merchant.name.equals(ocrMerchantName, ignoreCase = true) ||
                merchant.canonical.equals(ocrMerchantName, ignoreCase = true)
            ) {
                return merchant // 100% confidence, return immediately
            }

            // Fuzzy matching using Jaro-Winkler
            // Jaro-Winkler gives higher scores to strings that match from the beginning
            val score = jaroWinkler.apply(merchant.canonical.lowercase(), ocrMerchantName.lowercase())
            
            if (score > highestScore) {
                highestScore = score
                bestMatch = merchant
            }
        }

        // Only return if the confidence is at least 85% (0.85)
        return if (highestScore >= 0.85) bestMatch else null
    }
}
