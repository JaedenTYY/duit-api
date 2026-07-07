package com.duit.anomaly

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.coEvery
import io.mockk.mockk
import io.r2dbc.postgresql.codec.Json
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class AnomalyAlertServiceTest {
    private val repository = mockk<AnomalyAlertRepository>()
    private val service = AnomalyAlertService(repository, ObjectMapper())

    @Test
    fun `resolve alert updates status using json body status`() = runBlocking {
        val alertId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        coEvery {
            repository.updateStatus(alertId, userId, "dismissed")
        } returns alert(
            id = alertId,
            userId = userId,
            transactionId = transactionId,
            status = "dismissed"
        )

        val response = service.resolveAlert(alertId, userId, ResolveAnomalyRequest(status = "dismissed"))

        assertEquals(alertId, response.id)
        assertEquals(transactionId, response.transactionId)
        assertEquals("dismissed", response.status)
    }

    @Test
    fun `resolve alert rejects unsupported statuses`() {
        val error = assertThrows(RuntimeException::class.java) {
            runBlocking {
                service.resolveAlert(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    ResolveAnomalyRequest(status = "ignored")
                )
            }
        }

        assertEquals("Anomaly status must be either confirmed or dismissed", error.message)
    }

    private fun alert(
        id: UUID,
        userId: UUID,
        transactionId: UUID,
        status: String
    ) = AnomalyAlert(
        id = id,
        userId = userId,
        transactionId = transactionId,
        anomalyScore = BigDecimal("0.950000"),
        threshold = BigDecimal("0.800000"),
        features = Json.of("""{"amount_z_score": 0.95}"""),
        status = status,
        createdAt = Instant.parse("2026-07-07T00:00:00Z")
    )
}
