package com.duit.bill

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("bills")
data class Bill(
    @Id
    val id: UUID? = null,
    @Column("owner_user_id")
    val ownerUserId: UUID,
    @Column("merchant_name")
    val merchantName: String?,
    @Column("total_amount")
    val totalAmount: BigDecimal,
    val currency: String,
    val status: String = "draft",
    @Column("created_at")
    val createdAt: Instant = Instant.now(),
    @Column("updated_at")
    val updatedAt: Instant = Instant.now()
)

@Table("bill_items")
data class BillItem(
    @Id
    val id: UUID? = null,
    @Column("bill_id")
    val billId: UUID,
    val name: String,
    val quantity: BigDecimal,
    @Column("unit_price")
    val unitPrice: BigDecimal,
    @Column("line_total")
    val lineTotal: BigDecimal,
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
