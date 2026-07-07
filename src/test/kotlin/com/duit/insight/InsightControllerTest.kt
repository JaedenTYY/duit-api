package com.duit.insight

import com.fasterxml.jackson.databind.ObjectMapper
import io.r2dbc.postgresql.codec.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

class InsightControllerTest {
    private val objectMapper = ObjectMapper()

    @Test
    fun `maps insight content as structured json`() {
        val insight = Insight(
            id = UUID.randomUUID(),
            userId = UUID.randomUUID(),
            periodStart = LocalDate.parse("2026-07-01"),
            periodEnd = LocalDate.parse("2026-07-07"),
            content = Json.of(
                """
                {
                  "headline": "Food spending rose",
                  "summary": "Dining increased this week.",
                  "findings": [],
                  "recommendation": "Review cafe purchases.",
                  "positiveNote": "Transport stayed stable."
                }
                """.trimIndent()
            )
        )

        val dto = insight.toDto(objectMapper)

        assertEquals("Food spending rose", dto.content.get("headline").asText())
        assertEquals("Review cafe purchases.", dto.content.get("recommendation").asText())
    }
}
