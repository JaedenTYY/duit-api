package com.duit.merchant

import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Resolves a category snapshot for one user and one canonical merchant. It never
 * promotes a user action into the global merchants.category_id baseline.
 */
@Service
class MerchantCategoryResolutionService(
    private val merchantRepository: MerchantRepository,
    private val canonicalizer: MerchantCanonicalizer,
    private val preferenceService: UserMerchantCategoryPreferenceService,
    private val globalCategorisationService: GlobalMerchantCategorisationService
) {
    suspend fun resolveForMerchant(userId: UUID, merchant: Merchant): CategorisationResult {
        val merchantId = requireNotNull(merchant.id)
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

        return globalCategorisationService.categorise(merchant.name)
    }

    suspend fun resolveByMerchantName(userId: UUID, merchantName: String): CategorisationResult {
        val canonical = canonicalizer.canonicalise(merchantName)
        if (canonical.isBlank()) {
            return CategorisationResult.none(merchantName)
        }
        val existing = merchantRepository.findByCanonical(canonical)
        return if (existing != null) {
            resolveForMerchant(userId, existing)
        } else {
            globalCategorisationService.categorise(merchantName.trim())
        }
    }
}
