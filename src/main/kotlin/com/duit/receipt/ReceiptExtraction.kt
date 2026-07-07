package com.duit.receipt

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import org.springframework.data.domain.Persistable
import org.springframework.data.annotation.Transient
import io.r2dbc.postgresql.codec.Json
import java.time.Instant
import java.util.UUID

@Table("receipt_extractions")
data class ReceiptExtraction(
    @Id
    @get:JvmName("getPersistableId")
    val id: UUID = UUID.randomUUID(),
    @Column("user_id")
    val userId: UUID,
    @Column("transaction_id")
    val transactionId: UUID? = null,
    @Column("raw_ocr_text")
    val rawOcrText: String,
    @Column("extracted_data")
    val extractedData: Json,
    val confidence: String,
    val status: String = "pending",
    @Column("created_at")
    val createdAt: Instant = Instant.now()
) : Persistable<UUID> {
    @Transient
    var isNewEntity: Boolean = true

    override fun getId(): UUID = id
    override fun isNew(): Boolean = isNewEntity
}
