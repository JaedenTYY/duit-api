package com.duit.merchant

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class MerchantService(
    private val merchantRepository: MerchantRepository,
    private val categorisationService: MerchantCategorisationService,
    private val embeddingService: EmbeddingService,
    private val similarityRepository: MerchantSimilarityRepository
) {

    fun canonicalise(name: String): String = name.lowercase()
        .trim()
        .replace(Regex("[^a-z0-9]"), "")

    suspend fun findOrCreate(name: String): Merchant {
        val canonical = canonicalise(name)
        val existing = merchantRepository.findByCanonical(canonical)
        if (existing != null) return existing

        return try {
            val categorisation = categorisationService.categorise(name)
            
            val merchant = merchantRepository.save(
                Merchant(
                    name = name.trim(),
                    canonical = canonical,
                    categoryId = if (categorisation.confidence == ConfidenceLevel.HIGH) categorisation.categoryId else null
                )
            )
            
            try {
                val embedding = embeddingService.getEmbedding(name)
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
