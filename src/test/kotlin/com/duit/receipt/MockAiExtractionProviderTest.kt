package com.duit.receipt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MockAiExtractionProviderTest {
    @Test
    fun `returns fixed receipt data for local testing`() = runBlocking {
        val data = MockAiExtractionProvider().extract("ignored", 0.99)

        assertEquals("Drip & Brew Cafe", data.merchantName)
        assertEquals("MYR", data.currency)
        assertEquals("69.96", data.total.toPlainString())
        assertEquals(4, data.lineItems.size)
    }
}
