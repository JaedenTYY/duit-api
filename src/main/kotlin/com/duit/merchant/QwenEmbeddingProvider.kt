package com.duit.merchant

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import java.util.Random

@Component("qwenEmbeddingProvider")
class QwenEmbeddingProvider(
    private val webClientBuilder: WebClient.Builder,
    @Value("\${ai.qwen.api-key:}") private val apiKey: String,
    @Value("\${ai.qwen.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") private val baseUrl: String
) : EmbeddingProvider {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val webClient = webClientBuilder.baseUrl(baseUrl).build()

    override suspend fun getEmbedding(text: String): List<Float> {
        if (apiKey.isBlank()) {
            logger.warn("Qwen API key is blank, falling back to mock embedding.")
            return generateMock(text)
        }
        
        try {
            val request = mapOf(
                "model" to "text-embedding-v2",
                "input" to text
            )

            val response = webClient.post()
                .uri("/embeddings")
                .header("Authorization", "Bearer $apiKey")
                .bodyValue(request)
                .retrieve()
                .awaitBody<QwenEmbeddingResponse>()

            return response.data.firstOrNull()?.embedding ?: generateMock(text)
        } catch (e: Exception) {
            logger.error("Failed to generate embedding with Qwen, falling back to mock", e)
            return generateMock(text)
        }
    }

    private fun generateMock(text: String): List<Float> {
        val random = Random(text.hashCode().toLong())
        return List(384) { random.nextFloat() * 2 - 1 }
    }
}

data class QwenEmbeddingResponse(
    val data: List<QwenEmbeddingData>
)

data class QwenEmbeddingData(
    val embedding: List<Float>
)
