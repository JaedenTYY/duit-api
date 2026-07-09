package com.duit.anomaly

import com.duit.transaction.Transaction
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

@Component
class TransactionFeatureExtractor(
    @Value("\${app.anomaly.zone-id:Asia/Kuala_Lumpur}") zoneId: String
) {
    private val zone = ZoneId.of(zoneId)

    fun extract(
        transaction: Transaction,
        context: TransactionContext,
        model: OnlineAnomalyModel
    ): AnomalyFeatureVector {
        val localDateTime = transaction.occurredAt.atZone(zone)
        val hour = localDateTime.hour
        val day = localDateTime.dayOfWeek.value
        val categoryKey = transaction.categoryId?.toString() ?: UNCATEGORIZED
        val merchantKey = transaction.merchantId?.toString() ?: UNKNOWN_MERCHANT

        val globalDeviation = amountDeviation(transaction.amountMyr, model.amountStatistics)
        val categoryDeviation = model.categoryStatistics[categoryKey]
            ?.let { amountDeviation(transaction.amountMyr, it) }
            ?: 0.0
        val amountDeviation = max(globalDeviation, categoryDeviation)
        val merchantRarity = rarity(model.merchantCounts[merchantKey] ?: 0L, model.observationCount, 0.10)
        val categoryRarity = rarity(model.categoryCounts[categoryKey] ?: 0L, model.observationCount, 0.08)
        val hourRarity = rarity(model.hourCounts[hour] ?: 0L, model.observationCount, 0.05)
        val dayRarity = rarity(model.dayOfWeekCounts[day] ?: 0L, model.observationCount, 0.08)
        val timeRarity = max(hourRarity, dayRarity * 0.5)

        val recent24Hours = model.recentSpend.filter {
            !it.occurredAt.isAfter(transaction.occurredAt) &&
                it.occurredAt.isAfter(transaction.occurredAt.minus(Duration.ofHours(24)))
        }
        val recentHourCount = recent24Hours.count {
            it.occurredAt.isAfter(transaction.occurredAt.minus(Duration.ofHours(1)))
        }
        val recentTotal = recent24Hours.fold(BigDecimal.ZERO) { total, spend ->
            total.add(spend.amount.toBigDecimal())
        }.add(transaction.amountMyr)
        val observedDays = model.firstObservedAt?.let {
            max(1.0, Duration.between(it, transaction.occurredAt).toHours().coerceAtLeast(0) / 24.0 + 1.0)
        } ?: 1.0
        val averageDailySpend = if (model.observationCount == 0L) {
            BigDecimal.ZERO
        } else {
            model.totalAmount.divide(BigDecimal.valueOf(observedDays), 8, RoundingMode.HALF_UP)
        }
        val velocityRatio = if (averageDailySpend.signum() == 0) {
            0.0
        } else {
            recentTotal.divide(averageDailySpend, 8, RoundingMode.HALF_UP).toDouble()
        }
        val velocity = max(
            ((velocityRatio - 1.5) / 3.5).coerceIn(0.0, 1.0),
            ((recentHourCount - 2.0) / 4.0).coerceIn(0.0, 1.0)
        )
        val drift = driftScore(model)

        val reasonCodes = buildList {
            if (amountDeviation >= 0.55) add(AMOUNT_REASON)
            if (merchantRarity >= 0.80) add(MERCHANT_REASON)
            if (categoryRarity >= 0.80) add(CATEGORY_REASON)
            if (timeRarity >= 0.70) add(TIME_REASON)
            if (velocity >= 0.60) add(VELOCITY_REASON)
            if (drift >= 0.65) add(DRIFT_REASON)
        }.ifEmpty {
            listOf(
                mapOf(
                    AMOUNT_REASON to amountDeviation,
                    MERCHANT_REASON to merchantRarity,
                    CATEGORY_REASON to categoryRarity,
                    TIME_REASON to timeRarity,
                    VELOCITY_REASON to velocity,
                    DRIFT_REASON to drift
                ).maxBy { it.value }.key
            )
        }
        val signature = "$merchantKey|$categoryKey|${reasonCodes.first()}"

        return AnomalyFeatureVector(
            amount = transaction.amountMyr.setScale(2, RoundingMode.HALF_UP).toPlainString(),
            currency = "MYR",
            merchantId = transaction.merchantId?.toString(),
            merchantName = context.merchantName,
            categoryId = transaction.categoryId?.toString(),
            categoryName = context.categoryName,
            hourOfDay = hour,
            dayOfWeek = day,
            hourSin = feature(sin(2 * PI * hour / 24.0)),
            hourCos = feature(cos(2 * PI * hour / 24.0)),
            daySin = feature(sin(2 * PI * (day - 1) / 7.0)),
            dayCos = feature(cos(2 * PI * (day - 1) / 7.0)),
            amountDeviation = feature(amountDeviation),
            merchantRarity = feature(merchantRarity),
            categoryRarity = feature(categoryRarity),
            timeRarity = feature(timeRarity),
            spendingVelocity = feature(velocity),
            gradualDrift = feature(drift),
            recentSpendTotal = recentTotal.setScale(2, RoundingMode.HALF_UP).toPlainString(),
            reasonCodes = reasonCodes,
            feedbackSignature = signature
        )
    }

    private fun amountDeviation(amount: BigDecimal, statistics: RunningStatistics): Double {
        if (statistics.count < 2) return 0.0
        val variance = statistics.m2
            .divide(BigDecimal.valueOf(statistics.count - 1), 8, RoundingMode.HALF_UP)
            .coerceAtLeast(BigDecimal.ZERO)
            .toDouble()
        val standardDeviation = sqrt(variance)
        if (standardDeviation < 0.01) {
            return if (amount > statistics.mean.multiply(BigDecimal("1.5"))) 1.0 else 0.0
        }
        val zScore = amount.subtract(statistics.mean).toDouble() / standardDeviation
        return ((zScore - 1.5) / 3.5).coerceIn(0.0, 1.0)
    }

    private fun rarity(count: Long, observations: Long, normalFrequency: Double): Double {
        if (observations == 0L || count == 0L) return 1.0
        val frequency = count.toDouble() / observations
        return ((normalFrequency - frequency) / normalFrequency).coerceIn(0.0, 1.0)
    }

    private fun driftScore(model: OnlineAnomalyModel): Double {
        val short = model.shortAmountEwma ?: return 0.0
        val long = model.longAmountEwma ?: return 0.0
        if (long.signum() <= 0) return 0.0
        val ratio = short.divide(long, 8, RoundingMode.HALF_UP).toDouble()
        return ((ratio - 1.15) / 0.75).coerceIn(0.0, 1.0)
    }

    private fun feature(value: Double): BigDecimal =
        BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP)

    companion object {
        const val AMOUNT_REASON = "UNUSUALLY_LARGE_AMOUNT"
        const val MERCHANT_REASON = "UNUSUAL_MERCHANT"
        const val CATEGORY_REASON = "UNUSUAL_CATEGORY"
        const val TIME_REASON = "UNUSUAL_TIME"
        const val VELOCITY_REASON = "HIGH_SPENDING_VELOCITY"
        const val DRIFT_REASON = "GRADUAL_SPENDING_DRIFT"
        private const val UNCATEGORIZED = "uncategorized"
        private const val UNKNOWN_MERCHANT = "unknown"
    }
}
