package com.duit.anomaly

import com.duit.transaction.Transaction
import org.springframework.stereotype.Component
import kotlin.math.ln1p

data class HstFeatureVector(val values: List<Double>) {
    init {
        require(values.all(Double::isFinite)) {
            "Half-Space Trees features must contain finite values only"
        }
        require(values.all { it in 0.0..1.0 }) {
            "Half-Space Trees features must be within [0.0, 1.0]"
        }
    }
}

@Component
class HstFeatureProjector(
    properties: AnomalyProperties
) {
    private val amountReferenceMyr = properties.hst.amountReferenceMyr
    private val amountLogDenominator = ln1p(amountReferenceMyr)

    fun project(
        transaction: Transaction,
        explanationFeatures: AnomalyFeatureVector
    ): HstFeatureVector {
        val boundedAmount = transaction.amountMyr.toDouble().coerceIn(0.0, amountReferenceMyr)
        val values = listOf(
            ln1p(boundedAmount) / amountLogDenominator,
            bounded(explanationFeatures.amountDeviation),
            bounded(explanationFeatures.merchantRarity),
            bounded(explanationFeatures.categoryRarity),
            mapCyclical(explanationFeatures.hourSin),
            mapCyclical(explanationFeatures.hourCos),
            mapCyclical(explanationFeatures.daySin),
            mapCyclical(explanationFeatures.dayCos),
            bounded(explanationFeatures.timeRarity),
            bounded(explanationFeatures.spendingVelocity),
            bounded(explanationFeatures.gradualDrift)
        )
        return HstFeatureVector(values)
    }

    private fun bounded(value: java.math.BigDecimal): Double =
        value.toDouble().also {
            require(it.isFinite()) { "Half-Space Trees features must be finite" }
        }.coerceIn(0.0, 1.0)

    private fun mapCyclical(value: java.math.BigDecimal): Double {
        val raw = value.toDouble()
        require(raw.isFinite()) { "Cyclical Half-Space Trees features must be finite" }
        return ((raw.coerceIn(-1.0, 1.0) + 1.0) / 2.0).coerceIn(0.0, 1.0)
    }

    companion object {
        const val FEATURE_SCHEMA_VERSION = 1
        const val PROJECTION_VERSION = 1

        val FEATURE_NAMES = listOf(
            "amount_log_myr",
            "amount_deviation",
            "merchant_rarity",
            "category_rarity",
            "hour_sin_mapped",
            "hour_cos_mapped",
            "day_sin_mapped",
            "day_cos_mapped",
            "time_rarity",
            "spending_velocity",
            "gradual_drift"
        )
    }
}
