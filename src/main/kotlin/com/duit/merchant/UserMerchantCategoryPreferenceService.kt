package com.duit.merchant

import com.duit.category.CategoryRepository
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class UserMerchantCategoryPreferenceService(
    private val preferenceRepository: UserMerchantCategoryPreferenceRepository,
    private val merchantRepository: MerchantRepository,
    private val categoryRepository: CategoryRepository
) {
    suspend fun find(userId: UUID, merchantId: UUID): UserMerchantCategoryPreference? =
        preferenceRepository.findByUserIdAndMerchantId(userId, merchantId)

    suspend fun upsert(
        userId: UUID,
        merchantId: UUID,
        categoryId: UUID,
        source: UserMerchantCategoryPreferenceSource
    ): UserMerchantCategoryPreference {
        requireMerchant(merchantId)
        requireCategory(categoryId)
        return preferenceRepository.upsert(userId, merchantId, categoryId, source)
    }

    suspend fun delete(userId: UUID, merchantId: UUID) {
        requireMerchant(merchantId)
        preferenceRepository.deleteByUserIdAndMerchantId(userId, merchantId)
    }

    suspend fun requireCategory(categoryId: UUID) {
        if (categoryRepository.findById(categoryId) == null) {
            throw MerchantCategoryNotFoundException("Category not found")
        }
    }

    private suspend fun requireMerchant(merchantId: UUID) {
        if (merchantRepository.findById(merchantId) == null) {
            throw MerchantNotFoundException("Merchant not found")
        }
    }
}
