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
}

private class TestJsonStatementProvider :
    JsonAiStatementParsingProvider(jacksonObjectMapper().findAndRegisterModules()) {
    override val name = "test"
    override fun parse(rawText: String): Mono<List<StatementDraftRow>> =
        Mono.fromCallable { parsePayload(rawText) }
}
