package com.duit.merchant

interface EmbeddingProvider {
    val name: String
    suspend fun getEmbedding(text: String): List<Float>
}
