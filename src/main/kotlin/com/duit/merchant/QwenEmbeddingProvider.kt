package com.duit.merchant

import com.duit.provider.*
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

@Component
class QwenEmbeddingProvider(
    @Value("\${qwen.api-key:}") private val apiKey: String,
    @Value("\${qwen.base-url:https://dashscope-intl.aliyuncs.com/compatible-mode/v1}") baseUrl: String,
    @Value("\${qwen.embedding-model:text-embedding-v2}") private val model: String = "text-embedding-v2"
) : EmbeddingProvider {
    override val name = "qwen"
    private val client = ProviderHttp.client(baseUrl, seconds = 15)

    override suspend fun getEmbedding(text: String): List<Float> {
        if (apiKey.isBlank()) throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        // Do not request an unsupported dimensions=384 parameter or truncate a different vector space.
        val response = client.post().uri("/embeddings")
            .header("Authorization", "Bearer $apiKey")
            .bodyValue(mapOf("model" to model, "input" to text))
            .retrieve().bodyToMono(QwenEmbeddingResponse::class.java).providerCall(15).awaitSingle()
        val values = response.data.singleOrNull()?.embedding
            ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        return EmbeddingVector.validate(values)
    }
}

data class QwenEmbeddingResponse(val data: List<QwenEmbeddingData> = emptyList())
data class QwenEmbeddingData(val embedding: List<Float>)
