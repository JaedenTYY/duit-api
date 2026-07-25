package com.duit.anomaly

import com.duit.transaction.Transaction
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.ZoneId

@Component
class OnlineAnomalyModelUpdater(
    @Value("\${app.anomaly.zone-id:Asia/Kuala_Lumpur}") zoneId: String
) {
    private val zone = ZoneId.of(zoneId)

    fun update(model: OnlineAnomalyModel, transaction: Transaction): OnlineAnomalyModel {
        val categoryKey = transaction.categoryId?.toString() ?: "uncategorized"
        val merchantKey = transaction.merchantId?.toString() ?: "unknown"
        val localDateTime = transaction.occurredAt.atZone(zone)
        val categoryStatistics = model.categoryStatistics.toMutableMap()
        if (categoryKey in categoryStatistics || categoryStatistics.size < MAX_CATEGORY_KEYS) {
            categoryStatistics[categoryKey] = updateStatistics(
                categoryStatistics[categoryKey] ?: RunningStatistics(),
                transaction.amountMyr
            )
        }
        val recentCutoff = transaction.occurredAt.minus(Duration.ofHours(24))
        val recentSpend = (
            model.recentSpend.filter {
                it.occurredAt.isAfter(recentCutoff) && !it.occurredAt.isAfter(transaction.occurredAt)
            } + RecentSpend(transaction.amountMyr.toPlainString(), transaction.occurredAt)
            ).takeLast(100)

        return model.copy(
            observationCount = model.observationCount + 1,
            amountStatistics = updateStatistics(model.amountStatistics, transaction.amountMyr),
            categoryStatistics = categoryStatistics,
            categoryCounts = incrementBounded(model.categoryCounts, categoryKey, MAX_CATEGORY_KEYS),
            merchantCounts = incrementBounded(model.merchantCounts, merchantKey, MAX_MERCHANT_KEYS),
            hourCounts = increment(model.hourCounts, localDateTime.hour),
            dayOfWeekCounts = increment(model.dayOfWeekCounts, localDateTime.dayOfWeek.value),
            recentSpend = recentSpend,
            totalAmount = model.totalAmount.add(transaction.amountMyr),
            firstObservedAt = listOfNotNull(model.firstObservedAt, transaction.occurredAt).minOrNull(),
            shortAmountEwma = ewma(model.shortAmountEwma, transaction.amountMyr, BigDecimal("0.25")),
            longAmountEwma = ewma(model.longAmountEwma, transaction.amountMyr, BigDecimal("0.03"))
        )
    }

    fun recordDismissal(model: OnlineAnomalyModel, signature: String): OnlineAnomalyModel =
        model.copy(
            dismissedSignatures = incrementBounded(
                model.dismissedSignatures,
                signature,
                MAX_FEEDBACK_SIGNATURES
            )
        )

    private fun updateStatistics(statistics: RunningStatistics, value: BigDecimal): RunningStatistics {
        val nextCount = statistics.count + 1
        val delta = value.subtract(statistics.mean)
        val nextMean = statistics.mean.add(
            delta.divide(BigDecimal.valueOf(nextCount), 8, RoundingMode.HALF_UP)
        )
        val nextM2 = statistics.m2.add(delta.multiply(value.subtract(nextMean)))
        return RunningStatistics(nextCount, nextMean, nextM2)
    }

    private fun ewma(previous: BigDecimal?, value: BigDecimal, alpha: BigDecimal): BigDecimal =
        if (previous == null) {
            value
        } else {
            alpha.multiply(value).add(BigDecimal.ONE.subtract(alpha).multiply(previous))
                .setScale(8, RoundingMode.HALF_UP)
        }

    private fun <K> increment(counts: Map<K, Long>, key: K): Map<K, Long> =
        counts.toMutableMap().apply { this[key] = (this[key] ?: 0L) + 1L }

    private fun <K> incrementBounded(
        counts: Map<K, Long>,
        key: K,
        maximumKeys: Int
    ): Map<K, Long> {
        val updated = counts.toMutableMap()
        updated[key] = (updated[key] ?: 0L) + 1L
        while (updated.size > maximumKeys) {
            val leastUseful = updated.entries.minWith(
                compareBy<Map.Entry<K, Long>> { it.value }.thenBy { it.key.toString() }
            )
            updated.remove(leastUseful.key)
        }
        return updated
    }

    companion object {
        private const val MAX_CATEGORY_KEYS = 100
        private const val MAX_MERCHANT_KEYS = 1_000
        private const val MAX_FEEDBACK_SIGNATURES = 500
    }
}
