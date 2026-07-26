package com.duit.merchant

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class MerchantCategorisationTest {

    @Test
    fun `mock embedding provider generates deterministic 384d vector`() = runBlocking {
        val provider = MockEmbeddingProvider()
        val vector1 = provider.getEmbedding("STARBUCKS")
        val vector2 = provider.getEmbedding("STARBUCKS")
        val vector3 = provider.getEmbedding("MCDONALDS")

        assertEquals(384, vector1.size)
        assertEquals(vector1, vector2, "Same input should generate same vector")
        assertNotEquals(vector1, vector3, "Different input should generate different vectors")
    }

    @Test
    fun `categorisation service returns HIGH confidence when similarity is above 0_85`() = runBlocking {
        val mockEmbeddingService = mockk<EmbeddingService>()
        val mockRepository = mockk<MerchantSimilarityRepository>()
        
        val service = GlobalMerchantCategorisationService(mockEmbeddingService, mockRepository)
        
        val testEmbedding = List(384) { 0.1f }
        coEvery { mockEmbeddingService.getEmbedding("TEALIVE") } returns testEmbedding
        
        val categoryId = UUID.randomUUID()
        val nearestResult = MerchantSimilarityResult(UUID.randomUUID(), "TEALIVE MY", categoryId, 0.90)
        coEvery {
            mockRepository.findNearestCategorisedMerchant(testEmbedding, null)
        } returns nearestResult
        
        val result = service.categorise("TEALIVE")
        
        assertEquals(categoryId, result.categoryId)
        assertEquals(CategorisationSource.SEMANTIC_SIMILARITY, result.source)
        assertEquals(ConfidenceLevel.HIGH, result.confidence)
        assertEquals(0.90, result.similarityScore)
    }
    
    @Test
    fun `categorisation service returns MEDIUM confidence when similarity is between 0_70 and 0_85`() = runBlocking {
        val mockEmbeddingService = mockk<EmbeddingService>()
        val mockRepository = mockk<MerchantSimilarityRepository>()
        
        val service = GlobalMerchantCategorisationService(mockEmbeddingService, mockRepository)
        
        val testEmbedding = List(384) { 0.1f }
        coEvery { mockEmbeddingService.getEmbedding("TEALIVE") } returns testEmbedding
        
        val categoryId = UUID.randomUUID()
        val nearestResult = MerchantSimilarityResult(UUID.randomUUID(), "TEALIVE MY", categoryId, 0.80)
        coEvery {
            mockRepository.findNearestCategorisedMerchant(testEmbedding, null)
        } returns nearestResult
        
        val result = service.categorise("TEALIVE")
        
        assertEquals(categoryId, result.categoryId)
        assertEquals(ConfidenceLevel.MEDIUM, result.confidence)
        assertEquals(0.80, result.similarityScore)
    }

    @Test
    fun `categorisation service returns LOW confidence when similarity is below 0_70`() = runBlocking {
        val mockEmbeddingService = mockk<EmbeddingService>()
        val mockRepository = mockk<MerchantSimilarityRepository>()
        
        val service = GlobalMerchantCategorisationService(mockEmbeddingService, mockRepository)
        
        val testEmbedding = List(384) { 0.1f }
        coEvery { mockEmbeddingService.getEmbedding("TEALIVE") } returns testEmbedding
        
        val categoryId = UUID.randomUUID()
        val nearestResult = MerchantSimilarityResult(UUID.randomUUID(), "TEALIVE MY", categoryId, 0.60)
        coEvery {
            mockRepository.findNearestCategorisedMerchant(testEmbedding, null)
        } returns nearestResult
        
        val result = service.categorise("TEALIVE")
        
        assertEquals(categoryId, result.categoryId)
        assertEquals(ConfidenceLevel.LOW, result.confidence)
        assertEquals(0.60, result.similarityScore)
    }

    @Test
    fun `categorisation forwards an exact merchant exclusion and returns NONE without a candidate`() = runBlocking {
        val embeddingService = mockk<EmbeddingService>()
        val repository = mockk<MerchantSimilarityRepository>()
        val service = GlobalMerchantCategorisationService(embeddingService, repository)
        val merchantId = UUID.randomUUID()
        val embedding = List(384) { 0.1f }
        coEvery { embeddingService.getEmbedding("Exact Cafe") } returns embedding
        coEvery {
            repository.findNearestCategorisedMerchant(embedding, merchantId)
        } returns null

        val result = service.categorise("Exact Cafe", merchantId)

        assertEquals(CategorisationSource.NONE, result.source)
        assertNull(result.categoryId)
        assertNull(result.similarityScore)
        coVerify(exactly = 1) {
            repository.findNearestCategorisedMerchant(embedding, merchantId)
        }
    }
}
