package com.duit.receipt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OcrServiceTest {
    @Test
    fun `selects mock provider when configured`() = runBlocking {
        val mockProvider = MockOcrProvider()
        val sidecarProvider = SidecarOcrProvider("http://localhost:8082")
        val service = OcrService(listOf(mockProvider, sidecarProvider), "mock")

        val result = service.performOcr(byteArrayOf(), "image/jpeg")

        assertTrue(result.contains("Drip & Brew Cafe"))
        assertTrue(result.contains("RM69.96"))
    }

    @Test
    fun `returns provider name based on config`() {
        val service = OcrService(listOf(), "sidecar")
        assertEquals("sidecar", service.selectedProviderName())
    }
}
