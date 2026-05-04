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
    @Column("category_id")
    val categoryId: UUID? = null,
    val embedding: String? = null,
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
