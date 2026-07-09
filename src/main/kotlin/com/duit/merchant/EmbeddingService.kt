package com.duit.merchant

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationContext
import org.springframework.stereotype.Service

@Service
class EmbeddingService(
    private val applicationContext: ApplicationContext,
    @Value("\${ai.embedding.provider:mock}") private val providerName: String
) {
    private val provider: EmbeddingProvider by lazy {
        val beanName = "${providerName}EmbeddingProvider"
        applicationContext.getBean(beanName, EmbeddingProvider::class.java)
    }

    suspend fun getEmbedding(text: String): List<Float> {
        return provider.getEmbedding(text)
    }
}
