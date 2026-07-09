package com.duit.insight

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class WeeklyInsightContentFactoryTest {
    private val factory = WeeklyInsightContentFactory()

    @Test
    fun `builds structured monetary fields and week over week aggregation`() {
        val content = factory.create(
            snapshot(),
            InsightNarrative(
                headline = "Food spending increased",
                summary = "Your spending was higher than last week.",
                findings = listOf("Food was the main contributor."),
                recommendations = listOf("Set a weekly dining limit."),
                positiveNote = "You are reviewing this early.",
                riskLevel = RiskLevel.MEDIUM
            )
        )

        assertEquals("248.60", content.totalSpent)
        assertEquals(BigDecimal("18.4"), content.comparisonPercentage)
        assertEquals("Food & Dining", content.topCategories.first().categoryName)
        assertEquals("126.40", content.topCategories.first().amount)
        assertEquals(BigDecimal("50.8"), content.topCategories.first().percentage)
        assertEquals("Food & Dining", content.unusualIncreases.single().categoryName)
        assertEquals("38.00", content.topMerchants.first().amount)
        assertEquals("45.00", content.billSplitSettlements?.settledAmount)
    }

    @Test
    fun `serializes money as JSON strings and content as nested JSON`() {
        val content = factory.create(
            snapshot(),
            InsightNarrative(
                headline = "Weekly review",
                summary = "Summary",
                findings = listOf("Finding"),
                recommendations = listOf("Recommendation"),
                positiveNote = "Positive",
                riskLevel = RiskLevel.LOW
            )
        )

        val json = jacksonObjectMapper().findAndRegisterModules().valueToTree<com.fasterxml.jackson.databind.JsonNode>(content)

        assertTrue(json.isObject)
        assertTrue(json["totalSpent"].isTextual)
        assertTrue(json["topCategories"].isArray)
        assertTrue(json["findings"].isArray)
        assertTrue(json["recommendations"].isArray)
    }

    @Test
    fun `deserializes legacy insight JSON without new weekly fields`() {
        val content = jacksonObjectMapper().readValue<WeeklyInsightContent>(
            """
            {
              "headline": "Legacy headline",
              "summary": "Legacy summary",
              "findings": [{
                "category": "Food",
                "changePct": 10.0,
                "direction": "up",
                "commentary": "Legacy finding",
                "severity": "warning"
              }],
              "recommendation": "Legacy recommendation",
              "positiveNote": "Legacy positive note"
            }
            """.trimIndent()
        )

        assertEquals("Legacy headline", content.headline)
        assertEquals("0.00", content.totalSpent)
        assertEquals(emptyList<InsightCategory>(), content.topCategories)
        assertEquals(RiskLevel.LOW, content.riskLevel)
    }

    private fun snapshot() = WeeklySpendingSnapshot(
        periodStart = LocalDate.parse("2026-07-03"),
        periodEnd = LocalDate.parse("2026-07-09"),
        current = PeriodTotal(BigDecimal("248.6000"), 12),
        previous = PeriodTotal(BigDecimal("210.0000"), 10),
        currentCategories = listOf(
            CategoryTotal("Food & Dining", BigDecimal("126.4000")),
            CategoryTotal("Transport", BigDecimal("60.0000"))
        ),
        previousCategories = listOf(
            CategoryTotal("Food & Dining", BigDecimal("90.0000")),
            CategoryTotal("Transport", BigDecimal("58.0000"))
        ),
        topMerchants = listOf(MerchantTotal("ZUS Coffee", BigDecimal("38.0000"))),
        largestTransactions = listOf(
            LargestTransaction(
                "Grocer",
                "Food & Dining",
                BigDecimal("80.0000"),
                Instant.parse("2026-07-08T10:00:00Z")
            )
        ),
        billSettlements = BillSettlementAggregate(
            billsCreated = 1,
            participants = 3,
            paidParticipants = 2,
            settledAmount = BigDecimal("45.0000"),
            outstandingAmount = BigDecimal("20.0000")
        )
    )
}
