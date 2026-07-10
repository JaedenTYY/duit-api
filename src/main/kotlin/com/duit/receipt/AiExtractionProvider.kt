package com.duit.receipt

interface AiExtractionProvider {
    val name: String

    suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData
}
