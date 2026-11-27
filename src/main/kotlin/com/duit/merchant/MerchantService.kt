package com.duit.merchant

import kotlinx.coroutines.reactor.asFlux
import reactor.core.publisher.Flux
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes

@Service
class MerchantService(
    private val merchantRepository: MerchantRepository,
    private val canonicalizer: MerchantCanonicalizer,
    private val globalCategorisationService: GlobalMerchantCategorisationService,
    private val embeddingService: EmbeddingService,
    private val similarityRepository: MerchantSimilarityRepository,
    private val rateLimitCoordinator: RateLimitCoordinator
) {

    fun canonicalise(name: String): String = canonicalizer.canonicalise(name)

    fun findByIds(ids: Set<UUID>): Flux<Merchant> =
        if (ids.isEmpty()) Flux.empty() else merchantRepository.findAllById(ids).asFlux()

    suspend fun findById(id: UUID): Merchant? = merchantRepository.findById(id)

    suspend fun findOrCreate(
        userId: UUID,
        name: String,
        semanticCallMode: SemanticCallMode
    ): MerchantLookupResult {
        val validated = canonicalizer.validate(name)
        val canonical = validated.canonical
        val existing = merchantRepository.findByCanonical(canonical)
        if (existing != null) return MerchantLookupResult(existing)

        return when (semanticCallMode) {
            SemanticCallMode.INTERACTIVE -> rateLimitCoordinator.protectSuspend(
                RateLimitPolicyNames.MERCHANT_SEMANTIC,
                RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
            ) {
                createMerchant(validated, canonical, enrichSemantically = true)
            }
            SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION ->
                createMerchant(validated, canonical, enrichSemantically = true)
            SemanticCallMode.NO_PROVIDER_CALL ->
                createMerchant(validated, canonical, enrichSemantically = false)
        }
    }

    private suspend fun createMerchant(
        validated: ValidatedMerchantName,
        canonical: String,
        enrichSemantically: Boolean
    ): MerchantLookupResult {
        return try {
            val categorisation = if (enrichSemantically) {
                globalCategorisationService.categorise(validated.displayName)
            } else {
                null
            }

            val merchant = merchantRepository.save(
                Merchant(
                    name = validated.displayName,
                    canonical = canonical,
                    categoryId = categorisation?.categoryId?.takeIf {
                        categorisation.isAutomaticCategory()
                    }
                )
            )

            if (enrichSemantically) {
                try {
                    val embedding = embeddingService.getEmbedding(validated.displayName)
                    similarityRepository.updateMerchantEmbedding(merchant.id!!, embedding)
                } catch (error: Exception) {
                    if (error is java.util.concurrent.CancellationException) throw error
                    // Semantic enrichment is best-effort after the protected provider decision.
                }
            }

            MerchantLookupResult(
                merchantRepository.findById(merchant.id!!) ?: merchant,
                categorisation
            )
        } catch (e: DataIntegrityViolationException) {
            MerchantLookupResult(
                merchantRepository.findByCanonical(canonical)
                    ?: error("Merchant conflict resolution failed")
            )
        }
    }

    suspend fun search(query: String): List<MerchantResponse> {
        val validated = canonicalizer.validate(query)
        val pattern = "%${validated.canonical}%"
        return merchantRepository.searchByCanonicalPattern(pattern)
            .map { it.toResponse() }
            .toList()
    }
}

data class MerchantLookupResult(
    val merchant: Merchant,
    val semanticCategorisation: CategorisationResult? = null
)

data class MerchantResponse(val id: UUID, val name: String, val canonical: String)

fun Merchant.toResponse() = MerchantResponse(
    id = id ?: error("Merchant ID null"),
    name = name,
    canonical = canonical
)
