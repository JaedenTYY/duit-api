package com.duit.receipt

import com.duit.provider.*
import com.google.api.gax.core.FixedCredentialsProvider
import com.google.auth.oauth2.GoogleCredentials
import com.google.cloud.vision.v1.*
import com.google.protobuf.ByteString
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

@Component
class GoogleVisionOcrProvider(private val textDetector: GoogleVisionTextDetector) : OcrProvider {
    override val name = "google-vision"

    override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        val deadline = currentProviderDeadlineNanos()
        val detection = Mono.fromCallable { textDetector.detectText(imageBytes, deadline) }
            .subscribeOn(Schedulers.boundedElastic())
            .onErrorMap(::providerError)
            .awaitSingle()
        val text = detection.text.trim()
        if (text.isBlank()) throw ReceiptProcessingException("Google Vision could not extract text from image")
        val confidence = detection.confidence
        if (confidence != null && (!confidence.isFinite() || confidence !in 0.0..1.0)) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        // 0 is a conservative review signal for unknown confidence, not a measured probability.
        return OcrResult(text, confidence ?: 0.0, name)
    }
}

interface GoogleVisionTextDetector {
    fun detectText(imageBytes: ByteArray): GoogleVisionDetection
    fun detectText(imageBytes: ByteArray, deadlineNanos: Long?): GoogleVisionDetection = detectText(imageBytes)
}

data class GoogleVisionDetection(val text: String, val confidence: Double?)

@Component
class GoogleVisionSdkTextDetector(
    @Value("\${GOOGLE_APPLICATION_CREDENTIALS:}") private val credentialsPath: String,
    @Value("\${ocr.vision.deadline-seconds:25}") private val deadlineSeconds: Long = 25,
    @Value("\${ocr.provider:google-vision}") private val selectedProvider: String = "google-vision"
) : GoogleVisionTextDetector {
    @Volatile private var client: ImageAnnotatorClient? = null
    @Volatile private var closed = false

    @PostConstruct
    fun initialize() {
        require(deadlineSeconds in 1..30) { "Vision deadline must be between 1 and 30 seconds" }
        if (selectedProvider.trim().lowercase() == "google-vision") client()
    }

    override fun detectText(imageBytes: ByteArray): GoogleVisionDetection = detectText(imageBytes, null)

    override fun detectText(imageBytes: ByteArray, deadlineNanos: Long?): GoogleVisionDetection {
        val request = AnnotateImageRequest.newBuilder()
            .addFeatures(Feature.newBuilder().setType(Feature.Type.TEXT_DETECTION))
            .setImage(Image.newBuilder().setContent(ByteString.copyFrom(imageBytes)))
            // TEXT_DETECTION omits confidence scores unless they are requested.
            .setImageContext(ImageContext.newBuilder().setTextDetectionParams(
                TextDetectionParams.newBuilder().setEnableTextDetectionConfidenceScore(true)))
            .build()
        val annotator = client()
        val deadline = minOf(deadlineNanos ?: Long.MAX_VALUE,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(deadlineSeconds))
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw java.util.concurrent.TimeoutException()
        val rpcDeadline = io.grpc.Deadline.after(remaining, TimeUnit.NANOSECONDS)
        val context = com.google.api.gax.grpc.GrpcCallContext.createDefault()
            .withTimeoutDuration(Duration.ofNanos(remaining))
            .withCallOptions(io.grpc.CallOptions.DEFAULT.withDeadline(rpcDeadline))
        val future = annotator.batchAnnotateImagesCallable().futureCall(
            BatchAnnotateImagesRequest.newBuilder().addRequests(request).build(), context
        )
        val response = try {
            future.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS).responsesList.firstOrNull()
                ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        } catch (error: java.util.concurrent.ExecutionException) {
            when (val cause = error.cause) {
                is com.google.api.gax.rpc.DeadlineExceededException -> throw java.util.concurrent.TimeoutException()
                is CancellationException -> throw cause
                else -> throw ProviderFailure()
            }
        } catch (error: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw CancellationException("OCR cancelled")
        } finally {
            if (!future.isDone) future.cancel(true)
        }
        if (response.hasError()) throw ProviderFailure()
        val text = when {
            response.hasFullTextAnnotation() -> response.fullTextAnnotation.text
            response.textAnnotationsList.isNotEmpty() -> response.textAnnotationsList.first().description
            else -> ""
        }
        return GoogleVisionDetection(text, extractConfidence(response))
    }

    @PreDestroy
    @Synchronized
    fun close() {
        closed = true
        client?.close()
        client = null
    }

    @Synchronized
    private fun client(): ImageAnnotatorClient {
        check(!closed) { "Vision client is closed" }
        return client ?: createClient().also { client = it }
    }

    private fun createClient(): ImageAnnotatorClient {
        require(credentialsPath.isNotBlank()) { "Selected Vision provider requires GOOGLE_APPLICATION_CREDENTIALS" }
        val path = Path.of(credentialsPath)
        require(Files.isRegularFile(path) && Files.isReadable(path)) { "Vision credentials file is unavailable" }
        val credentials = try {
            Files.newInputStream(path).use { GoogleCredentials.fromStream(it) }
        } catch (_: Exception) { throw IllegalArgumentException("Vision credentials file is invalid") }
        val settings = ImageAnnotatorSettings.newBuilder()
            .setCredentialsProvider(FixedCredentialsProvider.create(credentials))
        configureDeadline(settings, deadlineSeconds)
        return ImageAnnotatorClient.create(settings.build())
    }

    companion object {
        internal fun configureDeadline(settings: ImageAnnotatorSettings.Builder, seconds: Long) {
            val deadline = Duration.ofSeconds(seconds)
            val call = settings.batchAnnotateImagesSettings()
            // Disable implicit GAX retries; the RPC and total call both have a real deadline.
            call.setRetryableCodes(emptySet())
            call.setRetrySettings(call.retrySettings.toBuilder()
                .setInitialRpcTimeoutDuration(deadline)
                .setMaxRpcTimeoutDuration(deadline)
                .setRpcTimeoutMultiplier(1.0)
                .setTotalTimeoutDuration(deadline).build())
        }

        internal fun extractConfidence(response: AnnotateImageResponse): Double? {
            if (!response.hasFullTextAnnotation()) return null
            val pages = response.fullTextAnnotation.pagesList
            val blockValues = pages.flatMap { page ->
                page.blocksList.map { it.confidence }.ifEmpty { listOf(page.confidence) }
            }
            val wordValues = pages.flatMap { it.blocksList }.flatMap { it.paragraphsList }
                .flatMap { it.wordsList }.map { it.confidence }
            if ((blockValues + wordValues).any { !it.isFinite() || it !in 0f..1f }) {
                throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            // Proto3 does not expose presence for this scalar. Zero may mean unspecified.
            // Vision does not document which levels it scores, so fall back from blocks to words.
            return listOf(blockValues, wordValues)
                .firstOrNull { values -> values.isNotEmpty() && values.none { it == 0f } }
                ?.average()
        }
    }
}
