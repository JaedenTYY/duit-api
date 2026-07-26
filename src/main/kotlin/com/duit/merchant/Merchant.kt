package com.duit.merchant

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant
import java.util.UUID

@Table("merchants")
data class Merchant(
    @Id
    val id: UUID? = null,
    val name: String,
    val canonical: String,
    /** Global system baseline only; personal choices live in user_merchant_category_preferences. */
    @Column("category_id")
    val categoryId: UUID? = null,
    val embedding: String? = null,
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
