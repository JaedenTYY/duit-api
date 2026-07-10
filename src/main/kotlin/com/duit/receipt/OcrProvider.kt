package com.duit.receipt

interface OcrProvider {
    val name: String

    suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult
}

data class OcrResult(
    val text: String,
    val confidence: Double,
    val provider: String
)
