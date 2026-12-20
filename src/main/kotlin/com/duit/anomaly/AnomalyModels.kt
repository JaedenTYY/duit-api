package com.duit.anomaly

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class RunningStatistics(
    val count: Long = 0,
    val mean: BigDecimal = BigDecimal.ZERO,
    val m2: BigDecimal = BigDecimal.ZERO
)

data class RecentSpend(
    val amount: String,
    val occurredAt: Instant
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OnlineAnomalyModel(
    val algorithm: String? = null,
    val modelVersion: Int? = null,
    val hst: HalfSpaceTreeState? = null,
    val observationCount: Long = 0,
    val amountStatistics: RunningStatistics = RunningStatistics(),
    val categoryStatistics: Map<String, RunningStatistics> = emptyMap(),
    val categoryCounts: Map<String, Long> = emptyMap(),
    val merchantCounts: Map<String, Long> = emptyMap(),
    val hourCounts: Map<Int, Long> = emptyMap(),
    val dayOfWeekCounts: Map<Int, Long> = emptyMap(),
    val recentSpend: List<RecentSpend> = emptyList(),
    val totalAmount: BigDecimal = BigDecimal.ZERO,
    val firstObservedAt: Instant? = null,
    val shortAmountEwma: BigDecimal? = null,
    val longAmountEwma: BigDecimal? = null,
    val dismissedSignatures: Map<String, Long> = emptyMap()
)

data class TransactionContext(
    val merchantName: String,
    val categoryName: String
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnomalyFeatureVector(
    val amount: String = "0.00",
    val currency: String = "MYR",
    val merchantId: String? = null,
    val merchantName: String = "Unknown merchant",
    val categoryId: String? = null,
    val categoryName: String = "Other",
    val hourOfDay: Int = 0,
    val dayOfWeek: Int = 1,
    val hourSin: BigDecimal = BigDecimal.ZERO,
    val hourCos: BigDecimal = BigDecimal.ONE,
    val daySin: BigDecimal = BigDecimal.ZERO,
    val dayCos: BigDecimal = BigDecimal.ONE,
    val amountDeviation: BigDecimal = BigDecimal.ZERO,
    val merchantRarity: BigDecimal = BigDecimal.ZERO,
    val categoryRarity: BigDecimal = BigDecimal.ZERO,
    val timeRarity: BigDecimal = BigDecimal.ZERO,
    val spendingVelocity: BigDecimal = BigDecimal.ZERO,
    val gradualDrift: BigDecimal = BigDecimal.ZERO,
    val recentSpendTotal: String = "0.00",
    val reasonCodes: List<String> = emptyList(),
    val feedbackSignature: String = "legacy"
)

data class AnomalyScoringResult(
    val score: BigDecimal,
    val threshold: BigDecimal,
    val rawHstMassDepthScore: Double?,
    val title: String,
    val explanation: String,
    val features: AnomalyFeatureVector,
    val isAnomaly: Boolean,
    val coldStart: Boolean
)

data class AnomalyAlert(
    val id: UUID,
    val userId: UUID,
    val transactionId: UUID,
    val anomalyScore: BigDecimal,
    val threshold: BigDecimal,
    val features: AnomalyFeatureVector,
    val title: String,
    val explanation: String,
    val status: AnomalyStatus,
    val createdAt: Instant
)

enum class AnomalyStatus {
    pending,
    confirmed,
    dismissed
}

data class ResolveAnomalyRequest(
    val status: AnomalyStatus? = null
)

data class AnomalyAlertResponse(
    val id: UUID,
    val transactionId: UUID,
    val title: String,
    val amount: String,
    val currency: String,
    val merchantName: String,
    val categoryName: String,
    val reason: String,
    val explanation: String,
    val anomalyScore: BigDecimal,
    val threshold: BigDecimal,
    val features: AnomalyFeatureVector,
    val status: AnomalyStatus,
    val createdAt: Instant,
    @field:io.swagger.v3.oas.annotations.media.Schema(description = "Why this was flagged, in everyday words.")
    val plainReasons: List<String> = emptyList(),
    val evidence: AnomalyEvidenceResponse? = null
)

/** Facts from the user's own history, shown next to an alert. Amounts are MYR; null when there is too little history. */
data class AnomalyEvidenceResponse(
    val usualLow: String?,
    val usualHigh: String?,
    val basedOn: Int,
    val biggestRecent: String?,
    val forFriends: String?
)

/** Everyday wording for each signal; the stored explanation keeps the model's own terms. */
fun AnomalyFeatureVector.plainReasons(): List<String> = reasonCodes.distinct().map { code ->
    when (code) {
        TransactionFeatureExtractor.AMOUNT_REASON -> "Much more than you usually spend on $categoryName"
        TransactionFeatureExtractor.MERCHANT_REASON -> "You don't often buy from $merchantName"
        TransactionFeatureExtractor.CATEGORY_REASON -> "You rarely spend on $categoryName"
        TransactionFeatureExtractor.TIME_REASON -> "At a time of day you don't usually spend"
        TransactionFeatureExtractor.VELOCITY_REASON -> "You've spent a lot in a short time"
        TransactionFeatureExtractor.DRIFT_REASON -> "Your purchases have been creeping up lately"
        else -> "Different from how you usually spend"
    }
}.ifEmpty { listOf("Different from how you usually spend") }

fun AnomalyAlert.toResponse() = AnomalyAlertResponse(
    id = id,
    transactionId = transactionId,
    title = title,
    amount = features.amount,
    currency = features.currency,
    merchantName = features.merchantName,
    categoryName = features.categoryName,
    reason = explanation,
    explanation = explanation,
    anomalyScore = anomalyScore,
    threshold = threshold,
    features = features,
    status = status,
    createdAt = createdAt,
    plainReasons = features.plainReasons()
)

data class AnomalyProcessingResult(
    val scoring: AnomalyScoringResult,
    val alert: AnomalyAlert?
)

data class StoredAnomalyProcessingResult(
    val transactionId: UUID,
    val transactionOccurredAt: Instant,
    val userId: UUID,
    val scoring: AnomalyScoringResult,
    val alertId: UUID?,
    val processedAt: Instant
)
