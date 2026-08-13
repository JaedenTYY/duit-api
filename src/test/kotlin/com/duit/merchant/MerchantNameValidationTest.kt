package com.duit.merchant

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

class MerchantNameValidationTest {
    private val merchantRepository = mockk<MerchantRepository>(relaxed = true)
    private val globalCategorisationService = mockk<GlobalMerchantCategorisationService>()
    private val embeddingService = mockk<EmbeddingService>()
    private val similarityRepository = mockk<MerchantSimilarityRepository>()
    private val rateLimitCoordinator = mockk<com.duit.ratelimit.RateLimitCoordinator>()
    private val service = MerchantService(
        merchantRepository = merchantRepository,
        canonicalizer = MerchantCanonicalizer(),
        globalCategorisationService = globalCategorisationService,
        embeddingService = embeddingService,
        similarityRepository = similarityRepository,
        rateLimitCoordinator = rateLimitCoordinator
    )

    @Test
    fun `findOrCreate rejects names without a canonical identity before repository access`() {
        listOf("", "   ", "---", "a".repeat(256)).forEach { invalidName ->
            assertThrows(InvalidMerchantNameException::class.java) {
                runBlocking {
                    service.findOrCreate(
                        java.util.UUID.randomUUID(),
                        invalidName,
                        SemanticCallMode.NO_PROVIDER_CALL
                    )
                }
            }
        }

        coVerify(exactly = 0) { merchantRepository.findByCanonical(any()) }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    @Test
    fun `search rejects names without a canonical identity before repository access`() {
        listOf("", "   ", "---", "a".repeat(256)).forEach { invalidName ->
            assertThrows(InvalidMerchantNameException::class.java) {
                runBlocking {
                    service.search(invalidName)
                }
            }
        }

        coVerify(exactly = 0) { merchantRepository.searchByCanonicalPattern(any()) }
    }

    @Test
    fun `search uses validated canonical pattern and preserves repository limit semantics`() = runBlocking {
        every { merchantRepository.searchByCanonicalPattern("%validmerchant%") } returns
            listOf(
                Merchant(UUID.randomUUID(), "Valid Merchant 1", "validmerchant1", null),
                Merchant(UUID.randomUUID(), "Valid Merchant 2", "validmerchant2", null)
            ).asFlow()

        val results = service.search(" Valid Merchant ")

        assertEquals(2, results.size)
        coVerify(exactly = 1) { merchantRepository.searchByCanonicalPattern("%validmerchant%") }
    }

    @Test
    fun `validated merchant trims display name and uses locale independent canonical identity`() {
        val validated = MerchantCanonicalizer().validate("  ZÜS Coffee!  ")

        assertEquals("ZÜS Coffee!", validated.displayName)
        assertEquals("zscoffee", validated.canonical)
    }

    @Test
    fun `interactive semantic denial occurs before categorisation or embedding providers`() {
        val userId = UUID.randomUUID()
        io.mockk.coEvery { merchantRepository.findByCanonical("unknownmerchant") } returns null
        io.mockk.coEvery {
            rateLimitCoordinator.protectSuspend<MerchantLookupResult>(
                com.duit.ratelimit.RateLimitPolicyNames.MERCHANT_SEMANTIC,
                any(),
                any()
            )
        } throws com.duit.ratelimit.RateLimitDeniedException(
            com.duit.ratelimit.LimitDenialKind.RATE,
            com.duit.ratelimit.RateLimitDecision(
                false,
                com.duit.ratelimit.RateLimitPolicyNames.MERCHANT_SEMANTIC,
                20,
                0,
                Duration.ofSeconds(10),
                Instant.now().plusSeconds(10)
            )
        )

        assertThrows(com.duit.ratelimit.RateLimitDeniedException::class.java) {
            runBlocking {
                service.findOrCreate(
                    userId,
                    "Unknown Merchant",
                    SemanticCallMode.INTERACTIVE
                )
            }
        }

        io.mockk.coVerify(exactly = 0) { globalCategorisationService.categorise(any(), any()) }
        io.mockk.coVerify(exactly = 0) { embeddingService.getEmbedding(any()) }
        io.mockk.coVerify(exactly = 0) { merchantRepository.save(any()) }
    }
}
