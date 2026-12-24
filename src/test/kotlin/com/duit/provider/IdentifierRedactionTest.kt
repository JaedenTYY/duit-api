package com.duit.provider

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class IdentifierRedactionTest {
    @Test
    fun `personal identifiers are hidden`() {
        mapOf(
            "Bill to aina.rahman@example.test now" to "Bill to **** now",
            "IC 900101-14-5678" to "IC ****",
            "Card 5123 4567 8901 2346" to "Card ****",
            "Card XXXX-XXXX-XXXX-2346" to "Card ****",
            "Tel: 012-345 6789" to "Tel: ****",
            "Tel: +60 12-345 6789" to "Tel: ****",
            "Account 514012345678" to "Account ****"
        ).forEach { (text, expected) -> assertEquals(expected, IdentifierRedaction.redact(text)) }
    }

    @Test
    fun `everything the AI has to read is left alone`() {
        val statement = """
            Statement date 31/12/2026
            2026-12-18  GRAB*A-7XK2MN KUALA LUMPUR      18.50-   1,234,567.89
            18/12  TNB BILL PAYMENT                     142.90 DR  12,345.6789
            20DEC  JAYA GROCER 0021                     RM1,020.00
            2 x Teh Ais 3.50   Total MYR 12345678901.25   SST 6%   INV-0021
        """.trimIndent()
        assertEquals(statement, IdentifierRedaction.redact(statement))
    }
}
