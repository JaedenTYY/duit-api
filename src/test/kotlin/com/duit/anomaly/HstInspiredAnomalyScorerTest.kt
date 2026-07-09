package com.duit.anomaly

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class HstInspiredAnomalyScorerTest {
    private val scorer = HstInspiredAnomalyScorer(BigDecimal("0.65"), 20)

    @Test
    fun `cold start suppresses alert even when score is high`() {
        val result = scorer.score(highRiskFeatures(), OnlineAnomalyModel(observationCount = 5))

        assertTrue(result.coldStart)
        assertFalse(result.isAnomaly)
        assertTrue(result.score >= result.threshold)
    }

    @Test
    fun `established model creates alert above threshold`() {
        val result = scorer.score(highRiskFeatures(), OnlineAnomalyModel(observationCount = 30))

        assertFalse(result.coldStart)
        assertTrue(result.isAnomaly)
    }

    @Test
    fun `normal transaction stays below threshold`() {
        val result = scorer.score(
            highRiskFeatures().copy(
                amountDeviation = BigDecimal("0.100000"),
                merchantRarity = BigDecimal.ZERO,
                categoryRarity = BigDecimal.ZERO,
                timeRarity = BigDecimal.ZERO,
                spendingVelocity = BigDecimal("0.100000"),
                gradualDrift = BigDecimal.ZERO,
                reasonCodes = listOf(TransactionFeatureExtractor.AMOUNT_REASON)
            ),
            OnlineAnomalyModel(observationCount = 30)
        )

        assertFalse(result.isAnomaly)
        assertTrue(result.score < result.threshold)
    }

    @Test
    fun `repeated dismissals reduce identical false positive score`() {
        val features = highRiskFeatures()
        val result = scorer.score(
            features,
            OnlineAnomalyModel(
                observationCount = 30,
                dismissedSignatures = mapOf(features.feedbackSignature to 3)
            )
        )

        assertFalse(result.isAnomaly)
    }

    private fun highRiskFeatures() = AnomalyFeatureVector(
        amount = "500.00",
        currency = "MYR",
        merchantId = "merchant",
        merchantName = "New Merchant",
        categoryId = "category",
        categoryName = "Food & Dining",
        hourOfDay = 3,
        dayOfWeek = 4,
        hourSin = BigDecimal.ZERO,
        hourCos = BigDecimal.ONE,
        daySin = BigDecimal.ZERO,
        dayCos = BigDecimal.ONE,
        amountDeviation = BigDecimal("1.000000"),
        merchantRarity = BigDecimal("1.000000"),
        categoryRarity = BigDecimal("0.000000"),
        timeRarity = BigDecimal("1.000000"),
        spendingVelocity = BigDecimal("1.000000"),
        gradualDrift = BigDecimal.ZERO,
        recentSpendTotal = "500.00",
        reasonCodes = listOf(
            TransactionFeatureExtractor.AMOUNT_REASON,
            TransactionFeatureExtractor.MERCHANT_REASON
        ),
        feedbackSignature = "merchant|category|UNUSUALLY_LARGE_AMOUNT"
    )
}
