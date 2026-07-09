package com.duit.statement

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.test.StepVerifier

class MockStatementParsingProviderTest {
    @Test
    fun `returns realistic Malaysian debit and credit rows`() {
        StepVerifier.create(MockStatementParsingProvider().parse(""))
            .assertNext { rows ->
                assertEquals(5, rows.size)
                assertTrue(rows.any { it.merchantName == "ZUS Coffee" })
                assertTrue(rows.any { it.direction == StatementDirection.credit })
                assertTrue(rows.all { it.currency == "MYR" })
            }
            .verifyComplete()
    }
}
