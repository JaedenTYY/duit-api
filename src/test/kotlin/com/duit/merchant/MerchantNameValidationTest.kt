package com.duit.merchant

import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MerchantNameValidationTest {
    private val merchantRepository = mockk<MerchantRepository>(relaxed = true)
    private val globalCategorisationService = mockk<GlobalMerchantCategorisationService>()
    private val embeddingService = mockk<EmbeddingService>()
    private val similarityRepository = mockk<MerchantSimilarityRepository>()
    private val service = MerchantService(
        merchantRepository = merchantRepository,
        canonicalizer = MerchantCanonicalizer(),
        globalCategorisationService = globalCategorisationService,
        embeddingService = embeddingService,
        similarityRepository = similarityRepository
    )

    @Test
    fun `findOrCreate rejects names without a canonical identity before repository access`() {
        listOf("", "   ", "---", "a".repeat(256)).forEach { invalidName ->
            assertThrows(InvalidMerchantNameException::class.java) {
                runBlocking { service.findOrCreate(invalidName) }
            }
        }

        coVerify(exactly = 0) { merchantRepository.findByCanonical(any()) }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    @Test
    fun `validated merchant trims display name and uses locale independent canonical identity`() {
        val validated = MerchantCanonicalizer().validate("  ZÜS Coffee!  ")

        assertEquals("ZÜS Coffee!", validated.displayName)
        assertEquals("zscoffee", validated.canonical)
    }
}
