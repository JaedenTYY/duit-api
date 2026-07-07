package com.duit.insight

import io.r2dbc.postgresql.codec.Json
import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Table
import java.time.LocalDate
import java.time.Instant
import java.util.UUID

@Table("insights")
data class Insight(
    @Id val id: UUID? = null,
    val userId: UUID,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val content: Json,
    val generatedAt: Instant? = null
)
