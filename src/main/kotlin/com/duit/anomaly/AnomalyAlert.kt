package com.duit.anomaly

import io.r2dbc.postgresql.codec.Json
import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("anomaly_alerts")
data class AnomalyAlert(
    @Id val id: UUID? = null,
    val userId: UUID,
    val transactionId: UUID,
    val anomalyScore: BigDecimal,
    val threshold: BigDecimal,
    val features: Json,
    val status: String = "pending",
    val createdAt: Instant? = null
)
