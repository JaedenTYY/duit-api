package com.duit.merchant

import org.springframework.stereotype.Service
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitWebFilter

/**
 * Resolves a category snapshot for one user and one canonical merchant. It never
 * promotes a user action into the global merchants.category_id baseline.
 */
@Service
class MerchantCategoryResolutionService(
    private val merchantRepository: MerchantRepository,
    private val canonicalizer: MerchantCanonicalizer,
    private val preferenceService: UserMerchantCategoryPreferenceService,
    private val globalCategorisationService: GlobalMerchantCategorisationService,
    private val rateLimitCoordinator: RateLimitCoordinator
) {
    suspend fun resolveForMerchant(
        userId: UUID,
        merchant: Merchant,
        protectSemanticFallback: Boolean = false
    ): CategorisationResult {
        val merchantId = requireNotNull(merchant.id) { "Persisted merchant must have an ID" }
        val preference = preferenceService.find(userId, merchantId)
        if (preference != null) {
            return CategorisationResult(
                merchantId = merchantId,
                merchantName = merchant.name,
                categoryId = preference.categoryId,
                source = CategorisationSource.USER_PREFERENCE,
                personalised = true
            )
        }

        if (merchant.categoryId != null) {
            return CategorisationResult(
                merchantId = merchantId,
                merchantName = merchant.name,
                categoryId = merchant.categoryId,
                source = CategorisationSource.SYSTEM_MERCHANT,
                personalised = false
            )
        }

        return semanticCategorisation(
            userId,
            merchant.name,
            merchantId,
            protectSemanticFallback
        )
    }

    suspend fun resolveByMerchantName(
        userId: UUID,
        merchantName: String,
        protectSemanticFallback: Boolean = false
    ): CategorisationResult {
        val validated = canonicalizer.validate(merchantName)
        val canonical = validated.canonical
        val existing = merchantRepository.findByCanonical(canonical)
        return if (existing != null) {
            resolveForMerchant(userId, existing, protectSemanticFallback)
        } else {
            semanticCategorisation(
                userId,
                validated.displayName,
                protectSemanticFallback = protectSemanticFallback
            )
        }
    }

    private suspend fun semanticCategorisation(
        userId: UUID,
        merchantName: String,
        excludedMerchantId: UUID? = null,
        protectSemanticFallback: Boolean
    ): CategorisationResult {
        if (!protectSemanticFallback) {
            return globalCategorisationService.categorise(merchantName, excludedMerchantId)
        }
        return rateLimitCoordinator.protectSuspend(
                RateLimitWebFilter.MERCHANT_SEMANTIC,
                RateLimitSubject("user", userId.toString())
            ) {
                globalCategorisationService.categorise(merchantName, excludedMerchantId)
            }
    }
}
