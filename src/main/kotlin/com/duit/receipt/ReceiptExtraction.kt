package com.duit.receipt

import io.r2dbc.postgresql.codec.Json
import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant
import java.util.UUID

@Table("receipt_extractions")
data class ReceiptExtraction(
    @Id
    val id: UUID? = null,
    @Column("user_id")
    val userId: UUID,
    @Column("transaction_id")
    val transactionId: UUID? = null,
    @Column("transaction_occurred_at")
    val transactionOccurredAt: Instant? = null,
    @Column("image_hash")
    val imageHash: String? = null,
    @Column("raw_ocr_text")
    val rawOcrText: String,
    @Column("extracted_data")
    val extractedData: Json,
    val confidence: String,
    val status: String = "pending",
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
