package com.duit.receipt

import com.google.api.gax.core.FixedCredentialsProvider
import com.google.auth.oauth2.GoogleCredentials
import com.google.cloud.vision.v1.AnnotateImageRequest
import com.google.cloud.vision.v1.Feature
import com.google.cloud.vision.v1.Image
import com.google.cloud.vision.v1.ImageAnnotatorClient
import com.google.cloud.vision.v1.ImageAnnotatorSettings
import com.google.protobuf.ByteString
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path

@Component
class GoogleVisionOcrProvider(
    private val textDetector: GoogleVisionTextDetector
) : OcrProvider {
    override val name = "google-vision"

    override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        val detection = Mono.fromCallable { textDetector.detectText(imageBytes) }
            .subscribeOn(Schedulers.boundedElastic())
            .onErrorMap { error ->
                if (error is ReceiptProcessingException) {
                    error
                } else {
                    ReceiptProcessingException("Google Vision OCR failed: ${error.message}")
                }
            }
            .awaitSingle()

        val text = detection.text.trim()
        if (text.isBlank()) {
            throw ReceiptProcessingException("Google Vision could not extract text from image")
        }

        return OcrResult(
            text = text,
            confidence = detection.confidence.coerceIn(0.0, 1.0),
            provider = name
        )
    }
}

interface GoogleVisionTextDetector {
    fun detectText(imageBytes: ByteArray): GoogleVisionDetection
}

data class GoogleVisionDetection(
    val text: String,
    val confidence: Double
)

@Component
class GoogleVisionSdkTextDetector(
    @Value("\${GOOGLE_APPLICATION_CREDENTIALS:}") private val credentialsPath: String
) : GoogleVisionTextDetector {
    private var client: ImageAnnotatorClient? = null

    override fun detectText(imageBytes: ByteArray): GoogleVisionDetection {
        val image = Image.newBuilder()
            .setContent(ByteString.copyFrom(imageBytes))
            .build()
        val feature = Feature.newBuilder()
            .setType(Feature.Type.TEXT_DETECTION)
            .build()
        val request = AnnotateImageRequest.newBuilder()
            .addFeatures(feature)
            .setImage(image)
            .build()

        val response = client().batchAnnotateImages(listOf(request)).responsesList.firstOrNull()
            ?: throw ReceiptProcessingException("Google Vision returned no OCR response")

        if (response.hasError()) {
            throw ReceiptProcessingException(googleVisionErrorMessage(response.error.message))
        }

        val text = when {
            response.hasFullTextAnnotation() -> response.fullTextAnnotation.text
            response.textAnnotationsList.isNotEmpty() -> response.textAnnotationsList.first().description
            else -> ""
        }

        return GoogleVisionDetection(
            text = text,
            confidence = extractConfidence(response)
        )
    }

    @PreDestroy
    fun close() {
        client?.close()
    }

    private fun client(): ImageAnnotatorClient {
        client?.let { return it }
        return synchronized(this) {
            client ?: createClient().also { client = it }
        }
    }

    private fun createClient(): ImageAnnotatorClient {
        if (credentialsPath.isBlank()) {
            return ImageAnnotatorClient.create()
        }

        val path = Path.of(credentialsPath).toAbsolutePath()
        if (!Files.isRegularFile(path)) {
            throw ReceiptProcessingException("Google Vision credentials file does not exist: $path")
        }

        Files.newInputStream(path).use { input ->
            val settings = ImageAnnotatorSettings.newBuilder()
                .setCredentialsProvider(FixedCredentialsProvider.create(GoogleCredentials.fromStream(input)))
                .build()
            return ImageAnnotatorClient.create(settings)
        }
    }

    private fun extractConfidence(response: com.google.cloud.vision.v1.AnnotateImageResponse): Double {
        if (!response.hasFullTextAnnotation()) {
            return 1.0
        }

        val confidences = response.fullTextAnnotation.pagesList.flatMap { page ->
            page.blocksList.map { it.confidence }.ifEmpty { listOf(page.confidence) }
        }.filter { it > 0f }

        if (confidences.isEmpty()) {
            return 1.0
        }

        return confidences.average().coerceIn(0.0, 1.0)
    }

    private fun googleVisionErrorMessage(message: String): String {
        if (message.contains("Bad image data", ignoreCase = true)) {
            return "Google Vision could not read this image. Retake the receipt photo or export it as JPEG, PNG, or WebP."
        }

        return "Google Vision OCR error: $message"
    }
}
