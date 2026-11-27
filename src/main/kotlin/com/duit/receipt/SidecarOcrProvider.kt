package com.duit.receipt

import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import com.duit.provider.*
import kotlinx.coroutines.reactor.awaitSingle

@Component
class SidecarOcrProvider(
    @Value("\${ocr.service.url}") private val ocrUrl: String
) : OcrProvider {
    override val name = "sidecar"
    
    private val ocrClient = ProviderHttp.client(ocrUrl)

    override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        val bodyBuilder = MultipartBodyBuilder()
        bodyBuilder.part("file", imageBytes).contentType(MediaType.parseMediaType(contentType)).filename("receipt.jpg")

        val ocrResponse = try {
            ocrClient.post()
                .uri("/ocr")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(bodyBuilder.build()))
                .retrieve()
                .bodyToMono(OcrResponse::class.java).providerCall().awaitSingle()
        } catch (error: Exception) {
            if (error is ProviderFailure && error.status in setOf(413, 415, 422)) {
                throw ReceiptProcessingException("Receipt image could not be read", "Receipt image could not be read")
            }
            throw providerError(error)
        }

        if (ocrResponse.text.isBlank()) {
            throw ReceiptProcessingException("Could not extract text from image")
        }

        return OcrResult(
            text = ocrResponse.text,
            confidence = ocrResponse.confidence,
            provider = name
        )
    }

    data class OcrResponse(val text: String, val confidence: Double, val provider: String)
}
