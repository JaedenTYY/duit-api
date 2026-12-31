package com.duit.insight

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import io.swagger.v3.oas.annotations.media.Schema

data class Insight(
    val id: UUID,
    val userId: UUID,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val content: WeeklyInsightContent,
    val generatedAt: Instant
)

data class WeeklyInsightContent(
    val headline: String,
    val summary: String,
    val totalSpent: String = "0.00",
    val currency: String = "MYR",
    @field:Schema(types = ["number", "null"], requiredMode = Schema.RequiredMode.REQUIRED)
    val comparisonPercentage: BigDecimal? = BigDecimal.ZERO,
    val topCategories: List<InsightCategory> = emptyList(),
    val topMerchants: List<InsightMerchant> = emptyList(),
    val largestTransactions: List<InsightTransaction> = emptyList(),
    val unusualIncreases: List<CategoryIncrease> = emptyList(),
    val spendingTrend: SpendingTrend = SpendingTrend(
        direction = TrendDirection.STABLE,
        currentTotal = "0.00",
        previousTotal = "0.00",
        changePercentage = BigDecimal.ZERO
    ),
    val billSplitSettlements: BillSplitSettlementSummary? = null,
    val findings: List<InsightFinding>,
    val recommendation: String,
    val recommendations: List<String> = emptyList(),
    val positiveNote: String,
    val riskLevel: RiskLevel = RiskLevel.LOW
)

/** The expenses behind one review as they are now, which can differ from what the review was written from. */
data class InsightWeekResponse(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val currency: String = "MYR",
    val expenses: List<InsightWeekExpense>,
    val previousCategories: List<InsightWeekCategory>
)

data class InsightWeekExpense(
    val id: UUID,
    val name: String,
    val categoryName: String,
    @field:Schema(description = "Your own share, in ringgit.")
    val amount: String,
    val occurredAt: Instant
)

data class InsightWeekCategory(
    val categoryName: String,
    val amount: String
)

data class InsightCategory(
    val categoryName: String,
    val amount: String,
    val percentage: BigDecimal
)

data class InsightMerchant(
    val merchantName: String,
    val amount: String
)

data class InsightTransaction(
    val merchantName: String,
    val categoryName: String,
    val amount: String,
    val occurredAt: Instant
)

data class CategoryIncrease(
    val categoryName: String,
    val currentAmount: String,
    val previousAmount: String,
    val changePercentage: BigDecimal
)

data class SpendingTrend(
    val direction: TrendDirection,
    val currentTotal: String,
    val previousTotal: String,
    @field:Schema(types = ["number", "null"], requiredMode = Schema.RequiredMode.REQUIRED)
    val changePercentage: BigDecimal?
)

data class BillSplitSettlementSummary(
    val billsCreated: Long,
    val participants: Long,
    val paidParticipants: Long,
    val settledAmount: String,
    val outstandingAmount: String
)

data class InsightFinding(
    val category: String,
    val changePct: BigDecimal,
    val direction: FindingDirection,
    val commentary: String,
    val severity: FindingSeverity
)

enum class TrendDirection { UP, DOWN, STABLE, NEW }
enum class FindingDirection { up, down, stable }
enum class FindingSeverity { positive, neutral, warning, critical }
enum class RiskLevel { LOW, MEDIUM, HIGH }

data class PeriodTotal(
    val total: BigDecimal,
    val transactionCount: Long
)

data class CategoryTotal(
    val categoryName: String,
    val amount: BigDecimal
)

data class MerchantTotal(
    val merchantName: String,
    val amount: BigDecimal
)

data class LargestTransaction(
    val merchantName: String,
    val categoryName: String,
    val amount: BigDecimal,
    val occurredAt: Instant
)

data class BillSettlementAggregate(
    val billsCreated: Long,
    val participants: Long,
    val paidParticipants: Long,
    val settledAmount: BigDecimal,
    val outstandingAmount: BigDecimal
)

data class WeeklySpendingSnapshot(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val current: PeriodTotal,
    val previous: PeriodTotal,
    val currentCategories: List<CategoryTotal>,
    val previousCategories: List<CategoryTotal>,
    val topMerchants: List<MerchantTotal>,
    val largestTransactions: List<LargestTransaction>,
    val billSettlements: BillSettlementAggregate?
)
