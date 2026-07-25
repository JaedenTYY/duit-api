package com.duit.anomaly

import com.duit.transaction.Transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class OnlineAnomalyModelUpdaterTest {
    private val updater = OnlineAnomalyModelUpdater("Asia/Kuala_Lumpur")

    @Test
    fun `auxiliary cardinality and recent spending state remain bounded`() {
        val userId = UUID.randomUUID()
        var model = OnlineAnomalyModel()
        repeat(1_050) { index ->
            model = updater.update(
                model,
                Transaction(
                    id = UUID.randomUUID(),
                    userId = userId,
                    amount = BigDecimal.ONE,
                    currency = "MYR",
                    amountMyr = BigDecimal.ONE,
                    fxRate = BigDecimal.ONE,
                    merchantId = UUID.nameUUIDFromBytes("merchant-$index".toByteArray()),
                    categoryId = UUID.nameUUIDFromBytes("category-$index".toByteArray()),
                    description = null,
                    occurredAt = Instant.parse("2026-07-24T00:00:00Z")
                )
            )
            model = updater.recordDismissal(model, "signature-$index")
        }

        assertEquals(1_000, model.merchantCounts.size)
        assertEquals(100, model.categoryCounts.size)
        assertEquals(100, model.categoryStatistics.size)
        assertEquals(500, model.dismissedSignatures.size)
        assertTrue(model.recentSpend.size <= 100)
    }
}
