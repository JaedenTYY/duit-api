package com.duit.anomaly

import com.duit.transaction.Transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class TransactionFeatureExtractorTest {
    private val extractor = TransactionFeatureExtractor("Asia/Kuala_Lumpur")

    @Test
    fun `extracts amount rarity cyclic time velocity and drift features`() {
        val categoryId = UUID.randomUUID()
        val transaction = transaction(
            amount = "100.0000",
            occurredAt = Instant.parse("2026-07-09T19:00:00Z"),
            categoryId = categoryId,
            merchantId = UUID.randomUUID()
        )

        val features = extractor.extract(
            transaction,
            TransactionContext("New Merchant", "Food & Dining"),
            establishedModel(categoryId)
        )

        assertEquals("100.00", features.amount)
        assertEquals(3, features.hourOfDay)
        assertEquals(5, features.dayOfWeek)
        assertEquals(BigDecimal("1.000000"), features.amountDeviation)
        assertEquals(BigDecimal("1.000000"), features.merchantRarity)
        assertEquals(BigDecimal("0.000000"), features.categoryRarity)
        assertEquals(BigDecimal("1.000000"), features.spendingVelocity)
        assertTrue(features.gradualDrift >= BigDecimal("0.800000"))
        assertTrue(features.hourSin.scale() == 6)
        assertTrue(features.reasonCodes.contains(TransactionFeatureExtractor.AMOUNT_REASON))
        assertTrue(features.reasonCodes.contains(TransactionFeatureExtractor.MERCHANT_REASON))
    }

    private fun establishedModel(categoryId: UUID) = OnlineAnomalyModel(
        observationCount = 30,
        amountStatistics = RunningStatistics(30, BigDecimal("20.0000"), BigDecimal("725.0000")),
        categoryStatistics = mapOf(
            categoryId.toString() to RunningStatistics(30, BigDecimal("20.0000"), BigDecimal("725.0000"))
        ),
        categoryCounts = mapOf(categoryId.toString() to 30),
        merchantCounts = emptyMap(),
        hourCounts = mapOf(12 to 30),
        dayOfWeekCounts = mapOf(5 to 30),
        totalAmount = BigDecimal("600.0000"),
        firstObservedAt = Instant.parse("2026-06-09T19:00:00Z"),
        shortAmountEwma = BigDecimal("35.0000"),
        longAmountEwma = BigDecimal("20.0000")
    )

    private fun transaction(
        amount: String,
        occurredAt: Instant,
        categoryId: UUID?,
        merchantId: UUID?
    ) = Transaction(
        id = UUID.randomUUID(),
        userId = UUID.randomUUID(),
        amount = amount.toBigDecimal(),
        currency = "MYR",
        amountMyr = amount.toBigDecimal(),
        fxRate = BigDecimal.ONE,
        merchantId = merchantId,
        categoryId = categoryId,
        description = "not used by anomaly features",
        occurredAt = occurredAt
    )
}
