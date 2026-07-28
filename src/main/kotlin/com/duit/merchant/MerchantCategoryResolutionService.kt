package com.duit.merchant

import org.springframework.stereotype.Service
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes

enum class SemanticCallMode {
    INTERACTIVE,
    ENCLOSED_BY_EXPENSIVE_OPERATION,
    NO_PROVIDER_CALL
}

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
        semanticCallMode: SemanticCallMode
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
            semanticCallMode
        )
    }

    suspend fun resolveByMerchantName(
        userId: UUID,
        merchantName: String,
        semanticCallMode: SemanticCallMode
    ): CategorisationResult {
        val validated = canonicalizer.validate(merchantName)
        val canonical = validated.canonical
        val existing = merchantRepository.findByCanonical(canonical)
        return if (existing != null) {
            resolveForMerchant(userId, existing, semanticCallMode)
        } else {
            semanticCategorisation(
                userId,
                validated.displayName,
                semanticCallMode = semanticCallMode
            )
        }
    }

    private suspend fun semanticCategorisation(
        userId: UUID,
        merchantName: String,
        excludedMerchantId: UUID? = null,
        semanticCallMode: SemanticCallMode
    ): CategorisationResult {
        return when (semanticCallMode) {
            SemanticCallMode.NO_PROVIDER_CALL -> CategorisationResult.none(merchantName)
            SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION ->
                globalCategorisationService.categorise(merchantName, excludedMerchantId)
            SemanticCallMode.INTERACTIVE -> rateLimitCoordinator.protectSuspend(
                RateLimitPolicyNames.MERCHANT_SEMANTIC,
                RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
            ) {
                globalCategorisationService.categorise(merchantName, excludedMerchantId)
            }
        }
    }
}
