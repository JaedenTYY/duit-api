package com.duit.merchant

import com.duit.provider.ProviderFailure
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EmbeddingCorrectnessTest {
    @Test
    fun `semantic activation requires matching model identity before provider invocation`() = runBlocking {
        val provider = mockk<EmbeddingProvider>()
        every { provider.name } returns "huggingface"
        coEvery { provider.getEmbedding(any()) } returns List(384) { 1f }
        for (corpus in listOf("", "unknown", "different-384-dimensional-model")) {
            val service = EmbeddingService(listOf(provider), "huggingface", corpus)
            assertThrows(ProviderFailure::class.java) { runBlocking { service.getEmbedding("Cafe") } }
        }
        coVerify(exactly = 0) { provider.getEmbedding(any()) }
        val compatible = EmbeddingService(listOf(provider), "huggingface", HuggingFaceEmbeddingProvider.MODEL)
        assertEquals(384, compatible.getEmbedding("Cafe").size)
        coVerify(exactly = 1) { provider.getEmbedding("Cafe") }
    }

    @Test
    fun `vectors must be finite nonzero and exactly 384`() {
        for (vector in listOf(emptyList(), List(383) { 1f }, List(385) { 1f }, List(384) { 0f },
            List(384) { Float.NaN }, List(384) { Float.POSITIVE_INFINITY }, List(384) { Float.NEGATIVE_INFINITY })) {
            assertThrows(ProviderFailure::class.java) { EmbeddingVector.validate(vector) }
        }
        assertEquals(384, EmbeddingVector.validate(List(384) { 1f }).size)
    }
    @Test
    fun `explicit mock selection works but missing Qwen key cannot create fake vectors`() = runBlocking {
        val service = EmbeddingService(listOf(MockEmbeddingProvider()), " MOCK ")
        assertEquals(384, service.getEmbedding("商店 Kedai").size)
        assertThrows(ProviderFailure::class.java) {
            runBlocking { QwenEmbeddingProvider("", "http://localhost").getEmbedding("Cafe") }
        }
        assertThrows(IllegalArgumentException::class.java) { EmbeddingService(listOf(MockEmbeddingProvider()), "missing") }
    }
    @Test
    fun `unavailable semantics never queries similarity or fabricates confidence`() = runBlocking {
        val embeddings = mockk<EmbeddingService>()
        val repository = mockk<MerchantSimilarityRepository>()
        coEvery { embeddings.getEmbedding(any()) } throws ProviderFailure()
        val result = GlobalMerchantCategorisationService(embeddings, repository).categorise("Cafe")
        assertNull(result.similarityScore)
        coVerify(exactly = 0) { repository.findNearestCategorisedMerchant(any(), any()) }
    }
}
