package com.duit.receipt

import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody

@Component
class SidecarOcrProvider(
    @Value("\${ocr.service.url}") private val ocrUrl: String
) : OcrProvider {
    override val name = "sidecar"
    
    private val ocrClient = WebClient.builder().baseUrl(ocrUrl).build()

    override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        val bodyBuilder = MultipartBodyBuilder()
        bodyBuilder.part("file", imageBytes).contentType(MediaType.parseMediaType(contentType)).filename("receipt.jpg")

        val ocrResponse = try {
            ocrClient.post()
                .uri("/ocr")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(bodyBuilder.build()))
                .retrieve()
                .awaitBody<OcrResponse>()
        } catch (e: Exception) {
            throw ReceiptProcessingException("OCR service unavailable: ${e.message}")
        }

        if (ocrResponse.text.isBlank()) {
            throw ReceiptProcessingException("Could not extract text from image")
        }

        return OcrResult(
            text = ocrResponse.text,
            confidence = ocrResponse.confidence,
            provider = ocrResponse.provider
        )
    }

    data class OcrResponse(val text: String, val confidence: Double, val provider: String)
}
