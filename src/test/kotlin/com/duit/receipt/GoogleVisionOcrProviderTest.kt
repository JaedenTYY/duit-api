package com.duit.receipt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GoogleVisionOcrProviderTest {
    @Test
    fun `maps Google Vision detection to OCR result`() = runBlocking {
        val provider = GoogleVisionOcrProvider(
            StaticTextDetector(GoogleVisionDetection("  Cafe\nTotal 12.00  ", 0.82))
        )

        val result = provider.performOcr(byteArrayOf(1, 2, 3), "image/jpeg")

        assertEquals("Cafe\nTotal 12.00", result.text)
        assertEquals(0.82, result.confidence)
        assertEquals("google-vision", result.provider)
    }

    @Test
    fun `rejects blank Google Vision text with controlled error`() {
        val provider = GoogleVisionOcrProvider(
            StaticTextDetector(GoogleVisionDetection("   ", 0.71))
        )

        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { provider.performOcr(byteArrayOf(1), "image/jpeg") }
        }

        assertEquals("Google Vision could not extract text from image", error.message)
    }

    @Test
    fun `runs blocking detector on bounded elastic scheduler`() = runBlocking {
        val detector = ThreadRecordingTextDetector()
        val provider = GoogleVisionOcrProvider(detector)

        provider.performOcr(byteArrayOf(1), "image/jpeg")

        assertTrue(
            detector.threadName.contains("boundedElastic"),
            "Expected Vision detector to run on boundedElastic, but ran on ${detector.threadName}"
        )
    }

    private class StaticTextDetector(
        private val detection: GoogleVisionDetection
    ) : GoogleVisionTextDetector {
        override fun detectText(imageBytes: ByteArray): GoogleVisionDetection = detection
    }

    private class ThreadRecordingTextDetector : GoogleVisionTextDetector {
        lateinit var threadName: String

        override fun detectText(imageBytes: ByteArray): GoogleVisionDetection {
            threadName = Thread.currentThread().name
            return GoogleVisionDetection("Cafe\nTotal 12.00", 0.93)
        }
    }
}
