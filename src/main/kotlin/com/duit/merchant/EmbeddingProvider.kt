package com.duit.merchant

interface EmbeddingProvider {
    suspend fun getEmbedding(text: String): List<Float>
}
