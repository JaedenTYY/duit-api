package com.duit.receipt

import com.duit.provider.ProviderFailure
import com.google.cloud.vision.v1.AnnotateImageResponse
import com.google.cloud.vision.v1.BatchAnnotateImagesRequest
import com.google.cloud.vision.v1.Block
import com.google.cloud.vision.v1.ImageAnnotatorSettings
import com.google.cloud.vision.v1.Page
import com.google.cloud.vision.v1.Paragraph
import com.google.cloud.vision.v1.TextAnnotation
import com.google.cloud.vision.v1.Word
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import io.mockk.*

class ProviderConfidenceTest {
    @Test
    fun `unknown confidence is conservative and invalid confidence rejected`() = runBlocking {
        for (confidence in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.1, 1.1)) {
            val detector = object : GoogleVisionTextDetector {
                override fun detectText(imageBytes: ByteArray) = GoogleVisionDetection("Receipt", confidence)
            }
            assertThrows(ProviderFailure::class.java) { runBlocking { GoogleVisionOcrProvider(detector).performOcr(byteArrayOf(1), "image/jpeg") } }
        }
        val detector = object : GoogleVisionTextDetector {
            override fun detectText(imageBytes: ByteArray) = GoogleVisionDetection("Receipt", null)
        }
        assertEquals(0.0, GoogleVisionOcrProvider(detector).performOcr(byteArrayOf(1), "image/jpeg").confidence)
        assertNull(GoogleVisionSdkTextDetector.extractConfidence(AnnotateImageResponse.getDefaultInstance()))
    }
    @Test
    fun `confidence uses block scores then word scores and stays unknown without either`() {
        fun response(block: Float, vararg words: Float) = AnnotateImageResponse.newBuilder().setFullTextAnnotation(
            TextAnnotation.newBuilder().addPages(Page.newBuilder().addBlocks(Block.newBuilder().setConfidence(block)
                .addParagraphs(Paragraph.newBuilder().addAllWords(words.map { Word.newBuilder().setConfidence(it).build() }))))
        ).build()
        assertEquals(0.75, GoogleVisionSdkTextDetector.extractConfidence(response(0.75f, 0.25f)))
        assertEquals(0.5, GoogleVisionSdkTextDetector.extractConfidence(response(0f, 0.25f, 0.75f)))
        assertNull(GoogleVisionSdkTextDetector.extractConfidence(response(0f, 0f, 0.75f)))
        assertThrows(ProviderFailure::class.java) { GoogleVisionSdkTextDetector.extractConfidence(response(0.75f, 1.5f)) }
    }
    @Test
    fun `SDK has explicit bounded RPC and total deadline with no implicit retries`() {
        val settings = ImageAnnotatorSettings.newBuilder()
        GoogleVisionSdkTextDetector.configureDeadline(settings, 25)
        val call = settings.batchAnnotateImagesSettings()
        assertEquals(Duration.ofSeconds(25), call.retrySettings.totalTimeoutDuration)
        assertEquals(Duration.ofSeconds(25), call.retrySettings.maxRpcTimeoutDuration)
        assertTrue(call.retryableCodes.isEmpty())
        val detector = GoogleVisionSdkTextDetector("", selectedProvider = "mock")
        detector.initialize()
        detector.close()
        assertThrows(IllegalStateException::class.java) { detector.detectText(byteArrayOf(1)) }
    }
    @Test
    fun `SDK timeout cancels RPC future and shutdown closes reused client once`() {
        val client = mockk<com.google.cloud.vision.v1.ImageAnnotatorClient>()
        val callable = mockk<com.google.api.gax.rpc.UnaryCallable<com.google.cloud.vision.v1.BatchAnnotateImagesRequest, com.google.cloud.vision.v1.BatchAnnotateImagesResponse>>()
        val future = mockk<com.google.api.core.ApiFuture<com.google.cloud.vision.v1.BatchAnnotateImagesResponse>>()
        every { client.batchAnnotateImagesCallable() } returns callable
        val context = slot<com.google.api.gax.rpc.ApiCallContext>()
        val request = slot<BatchAnnotateImagesRequest>()
        every { callable.futureCall(capture(request), capture(context)) } returns future
        every { future.get(any(), java.util.concurrent.TimeUnit.NANOSECONDS) } throws java.util.concurrent.TimeoutException()
        every { future.isDone } returns false
        every { future.cancel(true) } returns true
        every { client.close() } just Runs
        val detector = GoogleVisionSdkTextDetector("unused", selectedProvider = "mock")
        org.springframework.test.util.ReflectionTestUtils.setField(detector, "client", client)
        val failure = assertThrows(ProviderFailure::class.java) {
            runBlocking { GoogleVisionOcrProvider(detector).performOcr(byteArrayOf(1), "image/jpeg") }
        }
        assertEquals(com.duit.provider.ProviderFailureReason.TIMEOUT, failure.reason)
        verify(exactly = 1) { future.cancel(true) }
        assertTrue(request.captured.getRequests(0).imageContext.textDetectionParams.enableTextDetectionConfidenceScore)
        assertTrue(requireNotNull(context.captured.timeoutDuration) <= Duration.ofSeconds(25))
        assertThrows(java.util.concurrent.TimeoutException::class.java) {
            detector.detectText(byteArrayOf(1), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1))
        }
        assertTrue(requireNotNull(context.captured.timeoutDuration) <= Duration.ofSeconds(1))
        detector.close(); detector.close()
        verify(exactly = 1) { client.close() }
    }

    @Test
    fun `all OCR providers pass through size and confidence validation`() {
        for (result in listOf(OcrResult("x".repeat(12001), 0.9, "fake"), OcrResult("x", Double.NaN, "fake"), OcrResult("bad\u0000text", 0.9, "fake"))) {
            val provider = object : OcrProvider {
                override val name = "fake"
                override suspend fun performOcr(imageBytes: ByteArray, contentType: String) = result
            }
            assertThrows(ProviderFailure::class.java) { runBlocking { OcrService(listOf(provider), "fake").performOcr(byteArrayOf(1), "image/jpeg") } }
        }
    }
}
