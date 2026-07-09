package com.duit.insight

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component

@Component
class WeeklyInsightPromptBuilder(
    private val objectMapper: ObjectMapper
) {
    fun build(snapshot: WeeklySpendingSnapshot): String {
        val structuredFacts = mapOf(
            "periodStart" to snapshot.periodStart,
            "periodEnd" to snapshot.periodEnd,
            "currency" to "MYR",
            "currentWeek" to mapOf(
                "totalSpent" to snapshot.current.total.toPlainString(),
                "transactionCount" to snapshot.current.transactionCount,
                "categories" to snapshot.currentCategories,
                "topMerchants" to snapshot.topMerchants,
                "largestTransactions" to snapshot.largestTransactions.map {
                    mapOf(
                        "merchantName" to it.merchantName,
                        "categoryName" to it.categoryName,
                        "amount" to it.amount.toPlainString(),
                        "occurredAt" to it.occurredAt
                    )
                },
                "billSplitSettlements" to snapshot.billSettlements
            ),
            "previousWeek" to mapOf(
                "totalSpent" to snapshot.previous.total.toPlainString(),
                "transactionCount" to snapshot.previous.transactionCount,
                "categories" to snapshot.previousCategories
            )
        )

        return """
            Create a concise weekly personal spending insight for a Malaysian user.
            Use only the structured facts below. Do not invent transactions, merchants, amounts, or percentages.
            Treat bill split data as settlement context, not as payment processing.
            Return only valid JSON with this exact shape:
            {
              "headline": "string",
              "summary": "string",
              "findings": ["string", "string"],
              "recommendations": ["string", "string"],
              "positiveNote": "string",
              "riskLevel": "LOW" | "MEDIUM" | "HIGH"
            }
            Keep findings and recommendations practical, non-judgmental, and no more than 160 characters each.
            Always provide at least one finding and one recommendation.

            Structured facts:
            ${objectMapper.writeValueAsString(structuredFacts)}
        """.trimIndent()
    }
}
