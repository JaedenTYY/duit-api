package com.duit.anomaly

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Initial HST-inspired streaming scorer, not a canonical Half-Space Trees implementation.
 *
 * Each bounded feature score represents how sparse the transaction is within one learned
 * region of the user's behaviour (amount, merchant, category, time, velocity, and drift).
 * The weighted ensemble and interaction terms approximate HST's "few observations in this
 * partition" intuition while keeping state explainable and cheap to update per transaction.
 */
@Component
class HstInspiredAnomalyScorer(
    @Value("\${app.anomaly.threshold:0.65}") threshold: BigDecimal,
    @Value("\${app.anomaly.min-observations:20}") private val minimumObservations: Long
) {
    private val threshold = threshold.setScale(6, RoundingMode.HALF_UP)

    fun score(features: AnomalyFeatureVector, model: OnlineAnomalyModel): AnomalyScoringResult {
        val amount = features.amountDeviation.toDouble()
        val merchant = features.merchantRarity.toDouble()
        val category = features.categoryRarity.toDouble()
        val time = features.timeRarity.toDouble()
        val velocity = features.spendingVelocity.toDouble()
        val drift = features.gradualDrift.toDouble()

        var rawScore =
            amount * 0.35 +
                merchant * 0.12 +
                category * 0.10 +
                time * 0.10 +
                velocity * 0.15 +
                drift * 0.18
        if (amount > 0.70 && velocity > 0.50) rawScore += 0.12
        if (drift > 0.75 && amount > 0.35) rawScore += 0.12

        val dismissals = model.dismissedSignatures[features.feedbackSignature] ?: 0L
        val feedbackReduction = (dismissals.coerceAtMost(3) * 0.08)
        val adjustedScore = (rawScore - feedbackReduction).coerceIn(0.0, 1.0)
        val score = BigDecimal.valueOf(adjustedScore).setScale(6, RoundingMode.HALF_UP)
        val coldStart = model.observationCount < minimumObservations
        val explanation = explanation(features)

        return AnomalyScoringResult(
            score = score,
            threshold = threshold,
            title = title(features.reasonCodes.first()),
            explanation = explanation,
            features = features,
            isAnomaly = !coldStart && score >= threshold,
            coldStart = coldStart
        )
    }

    private fun title(reasonCode: String): String = when (reasonCode) {
        TransactionFeatureExtractor.AMOUNT_REASON -> "Unusually large transaction"
        TransactionFeatureExtractor.MERCHANT_REASON -> "Unusual merchant"
        TransactionFeatureExtractor.CATEGORY_REASON -> "Unusual spending category"
        TransactionFeatureExtractor.TIME_REASON -> "Transaction at an unusual time"
        TransactionFeatureExtractor.VELOCITY_REASON -> "High spending velocity"
        TransactionFeatureExtractor.DRIFT_REASON -> "Spending pattern is trending upward"
        else -> "Unusual transaction detected"
    }

    private fun explanation(features: AnomalyFeatureVector): String {
        val explanations = features.reasonCodes.take(3).map { reason ->
            when (reason) {
                TransactionFeatureExtractor.AMOUNT_REASON ->
                    "This ${features.categoryName.lowercase()} transaction is much higher than your usual spending."
                TransactionFeatureExtractor.MERCHANT_REASON ->
                    "${features.merchantName} is new or uncommon in your spending history."
                TransactionFeatureExtractor.CATEGORY_REASON ->
                    "${features.categoryName} is unusual for your recent spending history."
                TransactionFeatureExtractor.TIME_REASON ->
                    "This transaction happened at an unusual time for your spending history."
                TransactionFeatureExtractor.VELOCITY_REASON ->
                    "Your spending frequency or total over the last 24 hours is unusually high."
                TransactionFeatureExtractor.DRIFT_REASON ->
                    "Your recent transaction amounts have been gradually increasing."
                else -> "This transaction differs from your usual spending behaviour."
            }
        }
        return explanations.joinToString(" ")
    }
}
