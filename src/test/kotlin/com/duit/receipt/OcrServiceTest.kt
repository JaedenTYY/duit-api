package com.duit.receipt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OcrServiceTest {
    @Test
    fun `selects mock provider when configured`() = runBlocking {
        val mockProvider = MockOcrProvider()
        val sidecarProvider = SidecarOcrProvider("http://localhost:8082")
        val service = OcrService(listOf(mockProvider, sidecarProvider), "mock")

        val result = service.performOcr(byteArrayOf(), "image/jpeg")

        assertTrue(result.text.contains("Drip & Brew Cafe"))
        assertTrue(result.text.contains("RM69.96"))
        assertEquals(0.99, result.confidence)
    }

    @Test
    fun `returns provider name based on config`() {
        val service = OcrService(listOf(), "sidecar")
        assertEquals("sidecar", service.selectedProviderName())
    }

    @Test
    fun `selects google vision provider when configured`() = runBlocking {
        val service = OcrService(listOf(StaticOcrProvider("google-vision")), "google-vision")

        val result = service.performOcr(byteArrayOf(), "image/jpeg")

        assertEquals("google-vision", service.selectedProviderName())
        assertEquals("google-vision", result.provider)
    }

    @Test
    fun `unsupported provider fails with controlled error`() {
        val service = OcrService(listOf(StaticOcrProvider("google-vision")), "unknown")

        val error = assertThrows(ReceiptProcessingException::class.java) {
            runBlocking { service.performOcr(byteArrayOf(), "image/jpeg") }
        }

        assertTrue(error.message!!.contains("Unsupported OCR provider 'unknown'"))
        assertTrue(error.message!!.contains("google-vision"))
    }

    private class StaticOcrProvider(override val name: String) : OcrProvider {
        override suspend fun performOcr(imageBytes: ByteArray, contentType: String) = OcrResult(
            text = "Receipt text",
            confidence = 0.87,
            provider = name
        )
    }
}
