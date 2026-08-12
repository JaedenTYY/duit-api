package com.duit.receipt

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("receipt_items")
data class ReceiptItem(
    @Id
    val id: UUID? = null,
    @Column("receipt_extraction_id")
    val receiptExtractionId: UUID,
    @Column("transaction_id")
    val transactionId: UUID? = null,
    @Column("transaction_occurred_at")
    val transactionOccurredAt: Instant? = null,
    val name: String,
    val quantity: BigDecimal,
    @Column("unit_price")
    val unitPrice: BigDecimal,
    @Column("line_total")
    val lineTotal: BigDecimal,
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
