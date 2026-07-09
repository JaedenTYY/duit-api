package com.duit.statement

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

class StatementPdfSupportTest {
    private val validator = StatementPdfValidator()
    private val hashing = StatementHashingService()

    @Test
    fun `rejects a non PDF upload`() {
        assertThrows(StatementValidationException::class.java) {
            validator.validate("statement.pdf", "application/pdf", "not a pdf".toByteArray())
        }
    }

    @Test
    fun `deduplicates equivalent parsed rows by stable row hash`() {
        val first = row("ZUS   Coffee")
        val duplicate = first.copy(merchantName = " zus coffee ")

        val rows = hashing.deduplicate(listOf(first, duplicate))

        assertEquals(1, rows.size)
        assertEquals(hashing.rowHash(first), hashing.rowHash(duplicate))
    }

    private fun row(merchant: String) = StatementDraftRow(
        occurredAt = Instant.parse("2026-07-02T04:00:00Z"),
        description = "DuitNow QR",
        merchantName = merchant,
        amount = BigDecimal("13.9000"),
        currency = "MYR",
        direction = StatementDirection.debit
    )
}
