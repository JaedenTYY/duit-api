package com.duit.merchant

import org.springframework.stereotype.Component

@Component("mockEmbeddingProvider")
class MockEmbeddingProvider : EmbeddingProvider {
    override val name = "mock"
    override suspend fun getEmbedding(text: String): List<Float> {
        // Generate a pseudo-random but deterministic 384-dimensional vector based on the string hash
        val seed = text.hashCode().toLong()
        val random = java.util.Random(seed)
        return List(384) { random.nextFloat() * 2 - 1 } // values between -1 and 1
    }
}
