package com.duit.merchant

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitWebFilter

class MerchantCategoryResolutionServiceTest {
    private val merchantRepository = mockk<MerchantRepository>()
    private val canonicalizer = MerchantCanonicalizer()
    private val preferenceService = mockk<UserMerchantCategoryPreferenceService>()
    private val globalService = mockk<GlobalMerchantCategorisationService>()
    private val rateLimitCoordinator = mockk<RateLimitCoordinator>()
    private val service = MerchantCategoryResolutionService(
        merchantRepository,
        canonicalizer,
        preferenceService,
        globalService,
        rateLimitCoordinator
    )

    init {
        coEvery {
            rateLimitCoordinator.protectSuspend<CategorisationResult>(any(), any(), any())
        } coAnswers {
            arg<suspend () -> CategorisationResult>(2).invoke()
        }
    }

    @Test
    fun `user preference wins over an exact system merchant category without embedding lookup`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val systemCategoryId = UUID.randomUUID()
        val preferredCategoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "Coffee House", "coffeehouse", systemCategoryId)
        coEvery { preferenceService.find(userId, merchantId) } returns preference(
            userId,
            merchantId,
            preferredCategoryId
        )

        val result = service.resolveForMerchant(userId, merchant)

        assertEquals(CategorisationSource.USER_PREFERENCE, result.source)
        assertEquals(preferredCategoryId, result.categoryId)
        assertEquals(true, result.personalised)
        assertNull(result.similarityScore)
        assertNull(result.confidence)
        coVerify(exactly = 0) { globalService.categorise(any(), any()) }
        coVerify(exactly = 0) {
            rateLimitCoordinator.protectSuspend<CategorisationResult>(any(), any(), any())
        }
    }

    @Test
    fun `preview endpoint protects only unknown semantic fallback`() = runBlocking {
        val userId = UUID.randomUUID()
        val semantic = CategorisationResult.none("Unknown Cafe")
        coEvery { merchantRepository.findByCanonical("unknowncafe") } returns null
        coEvery { globalService.categorise("Unknown Cafe", null) } returns semantic

        val result = service.resolveByMerchantName(
            userId,
            "Unknown Cafe",
            protectSemanticFallback = true
        )

        assertEquals(semantic, result)
        coVerify(exactly = 1) {
            rateLimitCoordinator.protectSuspend<CategorisationResult>(
                RateLimitWebFilter.MERCHANT_SEMANTIC,
                any(),
                any()
            )
        }
    }

    @Test
    fun `system merchant baseline wins over semantic similarity when no preference exists`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "Coffee House", "coffeehouse", categoryId)
        coEvery { preferenceService.find(userId, merchantId) } returns null

        val result = service.resolveForMerchant(userId, merchant)

        assertEquals(CategorisationSource.SYSTEM_MERCHANT, result.source)
        assertEquals(categoryId, result.categoryId)
        assertFalse(result.personalised)
        assertNull(result.similarityScore)
        coVerify(exactly = 0) { globalService.categorise(any(), any()) }
    }

    @Test
    fun `semantic result is used only after exact user and system sources are absent`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "New Cafe", "newcafe", null)
        val semantic = CategorisationResult(
            merchantId = UUID.randomUUID(),
            merchantName = "Similar Cafe",
            categoryId = categoryId,
            source = CategorisationSource.SEMANTIC_SIMILARITY,
            personalised = false,
            similarityScore = 0.88,
            confidence = ConfidenceLevel.HIGH
        )
        coEvery { preferenceService.find(userId, merchantId) } returns null
        coEvery { globalService.categorise("New Cafe", merchantId) } returns semantic

        val result = service.resolveForMerchant(userId, merchant)

        assertEquals(semantic, result)
        assertEquals(true, result.isAutomaticCategory())
        coVerify(exactly = 1) { globalService.categorise("New Cafe", merchantId) }
    }

    @Test
    fun `medium and low semantic results remain suggestions rather than automatic categories`() {
        val categoryId = UUID.randomUUID()
        val medium = CategorisationResult(
            merchantId = UUID.randomUUID(),
            merchantName = "Similar Cafe",
            categoryId = categoryId,
            source = CategorisationSource.SEMANTIC_SIMILARITY,
            personalised = false,
            similarityScore = 0.80,
            confidence = ConfidenceLevel.MEDIUM
        )
        val low = medium.copy(similarityScore = 0.60, confidence = ConfidenceLevel.LOW)

        assertFalse(medium.isAutomaticCategory())
        assertFalse(low.isAutomaticCategory())
    }

    @Test
    fun `unknown merchant name falls back to global semantic search without creating a merchant`() = runBlocking {
        val userId = UUID.randomUUID()
        val semantic = CategorisationResult.none("Unknown Merchant")
        coEvery { merchantRepository.findByCanonical("unknownmerchant") } returns null
        coEvery { globalService.categorise("Unknown Merchant", null) } returns semantic

        val result = service.resolveByMerchantName(userId, " Unknown Merchant ")

        assertEquals(semantic, result)
        coVerify(exactly = 1) { merchantRepository.findByCanonical("unknownmerchant") }
        coVerify(exactly = 1) { globalService.categorise("Unknown Merchant", null) }
    }

    private fun preference(userId: UUID, merchantId: UUID, categoryId: UUID) =
        UserMerchantCategoryPreference(
            userId = userId,
            merchantId = merchantId,
            categoryId = categoryId,
            source = UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH
        )
}
