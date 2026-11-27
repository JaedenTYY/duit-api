package com.duit.merchant

import com.duit.provider.*
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.stereotype.Component

@Service
class EmbeddingService(
    providers: List<EmbeddingProvider>,
    @Value("\${embedding.provider:disabled}") providerName: String,
    @Value("\${embedding.corpus-model:}") private val corpusModel: String = "",
    private val providerMetrics: ProviderMetrics? = null
) {
    private val provider = providerRegistry(providers) { it.name }[providerName.trim().lowercase()]
        ?: throw IllegalArgumentException("Unsupported embedding provider")

    suspend fun getEmbedding(text: String): List<Float> {
        val input = text.trim()
        if (input.isEmpty() || input.length > 255) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        if (provider.name == "huggingface" && corpusModel != HuggingFaceEmbeddingProvider.MODEL) {
            throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        }
        return providerMetrics.observeSuspend(ProviderOperation.EMBEDDING, provider.name) {
            EmbeddingVector.validate(providerBudget(15) { provider.getEmbedding(input) })
        }
    }
}

object EmbeddingVector {
    fun validate(values: List<Float>): List<Float> {
        if (values.size != 384 || values.any { !it.isFinite() } ||
            values.sumOf { it.toDouble() * it.toDouble() } <= 0.0) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        return values
    }
}

@Component
class DisabledEmbeddingProvider : EmbeddingProvider {
    override val name = "disabled"
    override suspend fun getEmbedding(text: String): List<Float> = throw ProviderFailure()
}
