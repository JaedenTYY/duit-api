package com.duit.merchant

import com.duit.provider.*
import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/** Dedicated Sentence Transformers sentence-embedding endpoint, with sentence-level pooling. */
@Component
class HuggingFaceEmbeddingProvider(
    @Value("\${embedding.huggingface.api-key:}") private val apiKey: String,
    @Value("\${embedding.huggingface.endpoint:}") private val endpoint: String
) : EmbeddingProvider {
    override val name = "huggingface"
    private val client = ProviderHttp.client(seconds = 15)

    override suspend fun getEmbedding(text: String): List<Float> {
        if (apiKey.isBlank() || endpoint.isBlank()) throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        val response = client.post().uri(endpoint).header("Authorization", "Bearer $apiKey")
            .bodyValue(mapOf("inputs" to text))
            .retrieve().bodyToMono(JsonNode::class.java).providerCall(15).awaitSingle()
        // Accept a single sentence vector or its one-element batch, never token-level tensors.
        val vector = if (response.isArray && response.size() == 1 && response[0].isArray) response[0] else response
        if (!vector.isArray || vector.size() != 384 || vector.any { !it.isNumber }) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        return EmbeddingVector.validate(vector.map { it.floatValue() })
    }

    companion object {
        const val MODEL = "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"
    }
}
