package com.duit.anomaly

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant
import java.util.UUID
import io.r2dbc.postgresql.codec.Json
import java.math.BigDecimal

data class AnomalyAlertResponse(
    val id: UUID,
    val transactionId: UUID,
    val reason: String, // Simplified reason for the user (e.g. "Unusually high charge for this category")
    val status: String,
    val createdAt: Instant
)

data class ResolveAnomalyRequest(
    val status: String // "confirmed" or "dismissed"
)
