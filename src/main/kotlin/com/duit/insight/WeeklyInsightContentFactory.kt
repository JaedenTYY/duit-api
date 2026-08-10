package com.duit.insight

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialTrend
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

data class InsightNarrative(
    val headline: String,
    val summary: String,
    val findings: List<String>,
    val recommendations: List<String>,
    val positiveNote: String,
    val riskLevel: RiskLevel
)

@Component
class WeeklyInsightContentFactory {
    private val moneyScale = 2
    fun create(snapshot: WeeklySpendingSnapshot, narrative: InsightNarrative): WeeklyInsightContent {
        val comparison = FinancialDecimalPolicy.percentageChange(snapshot.current.total, snapshot.previous.total)
        val unusualIncreases = unusualIncreases(snapshot)
        val findingBases = unusualIncreases.ifEmpty {
            snapshot.currentCategories.take(3).map {
                val previous = snapshot.previousCategories.firstOrNull { previous ->
                    previous.categoryName == it.categoryName
                }?.amount ?: BigDecimal.ZERO
                CategoryIncrease(
                    categoryName = it.categoryName,
                    currentAmount = money(it.amount),
                    previousAmount = money(previous),
                    changePercentage = FinancialDecimalPolicy.percentageChange(it.amount, previous).percentage
                        ?: BigDecimal("0.0")
                )
            }
        }

        val findings = narrative.findings.mapIndexed { index, commentary ->
            val basis = findingBases.getOrNull(index)
            val change = basis?.changePercentage ?: comparison.percentage ?: BigDecimal("0.0")
            InsightFinding(
                category = basis?.categoryName ?: "Weekly spending",
                changePct = change,
                direction = when {
                    change > BigDecimal("5.0") -> FindingDirection.up
                    change < BigDecimal("-5.0") -> FindingDirection.down
                    else -> FindingDirection.stable
                },
                commentary = commentary,
                severity = when {
                    change >= BigDecimal("50.0") -> FindingSeverity.critical
                    change >= BigDecimal("20.0") -> FindingSeverity.warning
                    change <= BigDecimal("-5.0") -> FindingSeverity.positive
                    else -> FindingSeverity.neutral
                }
            )
        }

        return WeeklyInsightContent(
            headline = narrative.headline,
            summary = narrative.summary,
            totalSpent = money(snapshot.current.total),
            currency = "MYR",
            comparisonPercentage = comparison.percentage,
            topCategories = snapshot.currentCategories.take(5).map {
                InsightCategory(
                    categoryName = it.categoryName,
                    amount = money(it.amount),
                    percentage = if (snapshot.current.total > BigDecimal.ZERO) {
                        FinancialDecimalPolicy.percentageOf(it.amount, snapshot.current.total)
                    } else {
                        BigDecimal("0.0")
                    }
                )
            },
            topMerchants = snapshot.topMerchants.map {
                InsightMerchant(it.merchantName, money(it.amount))
            },
            largestTransactions = snapshot.largestTransactions.map {
                InsightTransaction(
                    merchantName = it.merchantName,
                    categoryName = it.categoryName,
                    amount = money(it.amount),
                    occurredAt = it.occurredAt
                )
            },
            unusualIncreases = unusualIncreases,
            spendingTrend = SpendingTrend(
                direction = comparison.trend.toInsightTrend(),
                currentTotal = money(snapshot.current.total),
                previousTotal = money(snapshot.previous.total),
                changePercentage = comparison.percentage
            ),
            billSplitSettlements = snapshot.billSettlements?.let {
                BillSplitSettlementSummary(
                    billsCreated = it.billsCreated,
                    participants = it.participants,
                    paidParticipants = it.paidParticipants,
                    settledAmount = money(it.settledAmount),
                    outstandingAmount = money(it.outstandingAmount)
                )
            },
            findings = findings,
            recommendation = narrative.recommendations.first(),
            recommendations = narrative.recommendations,
            positiveNote = narrative.positiveNote,
            riskLevel = narrative.riskLevel
        )
    }

    private fun unusualIncreases(snapshot: WeeklySpendingSnapshot): List<CategoryIncrease> {
        val previousByCategory = snapshot.previousCategories.associateBy { it.categoryName }
        return snapshot.currentCategories.mapNotNull { current ->
            val previous = previousByCategory[current.categoryName]?.amount ?: return@mapNotNull null
            val change = FinancialDecimalPolicy.percentageChange(current.amount, previous).percentage
                ?: return@mapNotNull null
            if (change < BigDecimal("20.0")) return@mapNotNull null
            CategoryIncrease(
                categoryName = current.categoryName,
                currentAmount = money(current.amount),
                previousAmount = money(previous),
                changePercentage = change
            )
        }.sortedByDescending { it.changePercentage }.take(3)
    }

    private fun money(value: BigDecimal): String =
        value.setScale(moneyScale, RoundingMode.HALF_UP).toPlainString()

    private fun FinancialTrend.toInsightTrend(): TrendDirection = when (this) {
        FinancialTrend.UP -> TrendDirection.UP
        FinancialTrend.DOWN -> TrendDirection.DOWN
        FinancialTrend.STABLE -> TrendDirection.STABLE
        FinancialTrend.NEW -> TrendDirection.NEW
    }
}
