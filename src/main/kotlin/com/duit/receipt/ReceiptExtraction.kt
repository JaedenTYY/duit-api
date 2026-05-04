package com.duit.receipt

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
    @Column("raw_ocr_text")
    val rawOcrText: String,
    @Column("extracted_data")
    val extractedData: String,
    val confidence: String,
    val status: String = "pending",
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
