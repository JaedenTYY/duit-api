package com.duit.transaction

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("transactions")
data class Transaction(
    @Id
    val id: UUID? = null,
    @Column("user_id")
    val userId: UUID,
    val amount: BigDecimal,
    val currency: String,
    @Column("amount_myr")
    val amountMyr: BigDecimal,
    @Column("fx_rate")
    val fxRate: BigDecimal,
    @Column("merchant_id")
    val merchantId: UUID?,
    @Column("category_id")
    val categoryId: UUID?,
    val description: String?,
    val source: String = "manual",
    @Column("occurred_at")
    val occurredAt: Instant,
    @Column("created_at")
    val createdAt: Instant = Instant.now(),
    @Column("is_business")
    val isBusiness: Boolean = false,
    @Column("business_purpose")
    val businessPurpose: String? = null
)
