package com.duit.statement

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal

class StatementAiResponseParserTest {
    private val provider = TestJsonStatementProvider()

    @Test
    fun `parses validated AI rows into statement drafts`() {
        val json = """
            {
              "rows": [{
                "date": "2026-07-02",
                "description": "DUITNOW QR ZUS COFFEE",
                "merchantName": "ZUS Coffee",
                "amount": 13.90,
                "currency": "myr",
                "direction": "debit"
              }]
            }
        """.trimIndent()

        StepVerifier.create(provider.parse(json))
            .assertNext { rows ->
                assertEquals(1, rows.size)
                assertEquals("ZUS Coffee", rows.single().merchantName)
                assertEquals(BigDecimal("13.9000"), rows.single().amount)
                assertEquals(StatementDirection.debit, rows.single().direction)
            }
            .verifyComplete()
    }

    @Test
    fun `parses multiple debit and credit rows with canonical currency and trimmed text`() {
        val json = """
            {
              "rows": [
                {
                  "date": "2026-07-02",
                  "description": "  DUITNOW QR ZUS COFFEE  ",
                  "merchantName": "  ZUS Coffee  ",
                  "amount": 13.90,
                  "currency": "myr",
                  "direction": "debit"
                },
                {
                  "date": "2026-07-07",
                  "description": "SALARY CREDIT DUIT SDN BHD",
                  "merchantName": "Duit Sdn Bhd",
                  "amount": 3200.00,
                  "currency": "MYR",
                  "direction": "credit"
                }
              ]
            }
        """.trimIndent()

        StepVerifier.create(provider.parse(json))
            .assertNext { rows ->
                assertEquals(2, rows.size)
                assertEquals("DUITNOW QR ZUS COFFEE", rows[0].description)
                assertEquals("ZUS Coffee", rows[0].merchantName)
                assertEquals(BigDecimal("13.9000"), rows[0].amount)
                assertEquals("MYR", rows[0].currency)
                assertEquals(StatementDirection.debit, rows[0].direction)
                assertEquals(BigDecimal("3200.0000"), rows[1].amount)
                assertEquals(StatementDirection.credit, rows[1].direction)
            }
            .verifyComplete()
    }

    @Test
    fun `rejects unsupported row currency with a row-specific validation error`() {
        val json = """
            {
              "rows": [{
                "date": "2026-07-02",
                "description": "CARD SPEND",
                "merchantName": "Merchant",
                "amount": 13.90,
                "currency": "XAU",
                "direction": "debit"
              }]
            }
        """.trimIndent()

        StepVerifier.create(provider.parse(json))
            .expectErrorMessage("AI statement row 1 has an unsupported currency")
            .verify()
    }

    @Test
    fun `a row dated after today is refused because its year was read wrong`() {
        val today = java.time.LocalDate.parse("2026-12-22")
        fun row(date: String) = """{"rows":[{"date":"$date","description":"GRAB","merchantName":"Grab","amount":22.40,"currency":"MYR","direction":"debit"}]}"""

        assertEquals(1, provider.parseOn(row("2026-12-22"), today).size)
        val error = org.junit.jupiter.api.assertThrows<StatementValidationException> { provider.parseOn(row("2027-01-01"), today) }
        assertEquals("Statement row 1 is dated after today. Check the statement period and try again.", error.message)
    }

    @Test
    fun `the prompt gives today's date and asks for the transaction date`() {
        val prompt = provider.promptOn("statement text", java.time.LocalDate.parse("2026-12-22"))

        org.junit.jupiter.api.Assertions.assertTrue("Today is 2026-12-22." in prompt)
        org.junit.jupiter.api.Assertions.assertTrue("use the transaction date" in prompt)
        org.junit.jupiter.api.Assertions.assertTrue("take the year from the statement period" in prompt)
    }
}

private class TestJsonStatementProvider :
    JsonAiStatementParsingProvider(jacksonObjectMapper().findAndRegisterModules()) {
    override val name = "test"
    override fun parse(rawText: String): Mono<List<StatementDraftRow>> =
        Mono.fromCallable { parsePayload(rawText) }
    fun parseOn(rawJson: String, today: java.time.LocalDate) = parsePayload(rawJson, today)
    fun promptOn(rawText: String, today: java.time.LocalDate) = prompt(rawText, today)
}
