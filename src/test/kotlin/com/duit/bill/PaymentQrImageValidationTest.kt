package com.duit.bill

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

class PaymentQrImageValidationTest {
    private val service = PaymentQrProfileService(mockk(), mockk(), mockk())

    @Test
    fun `accepts uploaded pictures, https links and no image`() {
        assertDoesNotThrow { service.validateQrImage("data:image/png;base64,iVBORw0KGgo=") }
        assertDoesNotThrow { service.validateQrImage("data:image/jpeg;base64,/9j/4AAQ") }
        assertDoesNotThrow { service.validateQrImage("https://example.test/qr.png") }
        assertDoesNotThrow { service.validateQrImage(null) }
    }

    @Test
    fun `rejects other schemes, other types and oversized pictures`() {
        listOf(
            "javascript:alert(1)",
            "http://example.test/qr.png",
            "data:image/svg+xml;base64,PHN2Zz4=",
            "data:text/html;base64,PGgxPg==",
            "data:image/png;base64," + "A".repeat(200_000)
        ).forEach { value ->
            assertThrows(BillValidationException::class.java) { service.validateQrImage(value) }
        }
    }
}
