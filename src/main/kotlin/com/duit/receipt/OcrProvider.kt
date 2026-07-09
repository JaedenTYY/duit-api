package com.duit.receipt

interface OcrProvider {
    val name: String

    suspend fun performOcr(imageBytes: ByteArray, contentType: String): String
}
