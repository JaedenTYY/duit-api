package com.duit.merchant

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class MerchantService(
    private val merchantRepository: MerchantRepository,
    private val canonicalizer: MerchantCanonicalizer,
    private val globalCategorisationService: GlobalMerchantCategorisationService,
    private val embeddingService: EmbeddingService,
    private val similarityRepository: MerchantSimilarityRepository
) {

    fun canonicalise(name: String): String = canonicalizer.canonicalise(name)

    suspend fun findOrCreate(name: String): Merchant {
        val validated = canonicalizer.validate(name)
        val canonical = validated.canonical
        val existing = merchantRepository.findByCanonical(canonical)
        if (existing != null) return existing

        return try {
            val categorisation = globalCategorisationService.categorise(validated.displayName)
            
            val merchant = merchantRepository.save(
                Merchant(
                    name = validated.displayName,
                    canonical = canonical,
                    categoryId = categorisation.categoryId.takeIf { categorisation.isAutomaticCategory() }
                )
            )
            
            try {
                val embedding = embeddingService.getEmbedding(validated.displayName)
                similarityRepository.updateMerchantEmbedding(merchant.id!!, embedding)
            } catch (e: Exception) {
                // If embedding fails, just continue
            }
            
            merchantRepository.findById(merchant.id!!) ?: merchant
        } catch (e: DataIntegrityViolationException) {
            merchantRepository.findByCanonical(canonical)
                ?: error("Merchant conflict resolution failed for: $canonical")
        }
    }

    suspend fun search(query: String): List<MerchantResponse> {
        val pattern = "%${canonicalise(query)}%"
        return merchantRepository.searchByCanonicalPattern(pattern)
            .map { it.toResponse() }
            .toList()
    }
}

data class MerchantResponse(val id: UUID, val name: String, val canonical: String)

fun Merchant.toResponse() = MerchantResponse(
    id = id ?: error("Merchant ID null"),
    name = name,
    canonical = canonical
)
