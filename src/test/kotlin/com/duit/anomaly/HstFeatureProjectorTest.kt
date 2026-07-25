package com.duit.anomaly

import com.duit.transaction.Transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.math.ln1p

class HstFeatureProjectorTest {
    private val properties = AnomalyProperties(
        hst = HstProperties(
            windowSize = 4,
            sizeLimit = 1,
            amountReferenceMyr = 1_000.0,
            bootstrapLimit = 4
        )
    )
    private val projector = HstFeatureProjector(properties)

    @Test
    fun `projects fixed ordered bounded vector and maps cyclical values into unit interval`() {
        val projected = projector.project(
            transaction("99.00"),
            features().copy(
                hourSin = BigDecimal("-1.000000"),
                hourCos = BigDecimal.ZERO,
                daySin = BigDecimal.ONE,
                dayCos = BigDecimal("0.500000")
            )
        )

        assertEquals(HstFeatureProjector.FEATURE_NAMES.size, projected.values.size)
        assertEquals(ln1p(99.0) / ln1p(1_000.0), projected.values[0], 1e-12)
        assertEquals(0.25, projected.values[1], 0.0)
        assertEquals(0.75, projected.values[2], 0.0)
        assertEquals(0.0, projected.values[4], 0.0)
        assertEquals(0.5, projected.values[5], 0.0)
        assertEquals(1.0, projected.values[6], 0.0)
        assertEquals(0.75, projected.values[7], 0.0)
        assertTrue(projected.values.all { it in 0.0..1.0 && it.isFinite() })
    }

    @Test
    fun `clamps unusually large amount to fixed reference instead of changing scale`() {
        val atReference = projector.project(transaction("1000.00"), features())
        val aboveReference = projector.project(transaction("999999.00"), features())

        assertEquals(1.0, atReference.values.first(), 0.0)
        assertEquals(atReference.values.first(), aboveReference.values.first(), 0.0)
    }

    private fun features() = AnomalyFeatureVector(
        amountDeviation = BigDecimal("0.25"),
        merchantRarity = BigDecimal("0.75"),
        categoryRarity = BigDecimal("0.50"),
        hourSin = BigDecimal.ZERO,
        hourCos = BigDecimal.ONE,
        daySin = BigDecimal.ZERO,
        dayCos = BigDecimal.ONE,
        timeRarity = BigDecimal("0.30"),
        spendingVelocity = BigDecimal("0.40"),
        gradualDrift = BigDecimal("0.60")
    )

    private fun transaction(amount: String) = Transaction(
        id = UUID.randomUUID(),
        userId = UUID.randomUUID(),
        amount = amount.toBigDecimal(),
        currency = "MYR",
        amountMyr = amount.toBigDecimal(),
        fxRate = BigDecimal.ONE,
        merchantId = null,
        categoryId = null,
        description = null,
        occurredAt = Instant.parse("2026-07-24T00:00:00Z")
    )
}
