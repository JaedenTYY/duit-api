package com.duit.insight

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
    private val percentageScale = 1

    fun create(snapshot: WeeklySpendingSnapshot, narrative: InsightNarrative): WeeklyInsightContent {
        val comparison = percentageChange(snapshot.current.total, snapshot.previous.total)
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
                    changePercentage = percentageChange(it.amount, previous)
                )
            }
        }

        val findings = narrative.findings.mapIndexed { index, commentary ->
            val basis = findingBases.getOrNull(index)
            val change = basis?.changePercentage ?: comparison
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
            comparisonPercentage = comparison,
            topCategories = snapshot.currentCategories.take(5).map {
                InsightCategory(
                    categoryName = it.categoryName,
                    amount = money(it.amount),
                    percentage = if (snapshot.current.total > BigDecimal.ZERO) {
                        it.amount
                            .multiply(BigDecimal("100"))
                            .divide(snapshot.current.total, percentageScale, RoundingMode.HALF_UP)
                    } else {
                        BigDecimal.ZERO.setScale(percentageScale)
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
                direction = trendDirection(snapshot.current.total, snapshot.previous.total, comparison),
                currentTotal = money(snapshot.current.total),
                previousTotal = money(snapshot.previous.total),
                changePercentage = comparison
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

    fun percentageChange(current: BigDecimal, previous: BigDecimal): BigDecimal =
        if (previous.compareTo(BigDecimal.ZERO) == 0) {
            BigDecimal.ZERO.setScale(percentageScale)
        } else {
            current.subtract(previous)
                .multiply(BigDecimal("100"))
                .divide(previous, percentageScale, RoundingMode.HALF_UP)
        }

    private fun unusualIncreases(snapshot: WeeklySpendingSnapshot): List<CategoryIncrease> {
        val previousByCategory = snapshot.previousCategories.associateBy { it.categoryName }
        return snapshot.currentCategories.mapNotNull { current ->
            val previous = previousByCategory[current.categoryName]?.amount ?: return@mapNotNull null
            val change = percentageChange(current.amount, previous)
            if (change < BigDecimal("20.0")) return@mapNotNull null
            CategoryIncrease(
                categoryName = current.categoryName,
                currentAmount = money(current.amount),
                previousAmount = money(previous),
                changePercentage = change
            )
        }.sortedByDescending { it.changePercentage }.take(3)
    }

    private fun trendDirection(
        current: BigDecimal,
        previous: BigDecimal,
        comparison: BigDecimal
    ): TrendDirection = when {
        previous.compareTo(BigDecimal.ZERO) == 0 && current > BigDecimal.ZERO -> TrendDirection.NEW
        comparison > BigDecimal("5.0") -> TrendDirection.UP
        comparison < BigDecimal("-5.0") -> TrendDirection.DOWN
        else -> TrendDirection.STABLE
    }

    private fun money(value: BigDecimal): String =
        value.setScale(moneyScale, RoundingMode.HALF_UP).toPlainString()
}
