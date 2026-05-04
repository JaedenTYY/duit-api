package com.duit.category

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant
import java.util.UUID

@Table("categories")
data class Category(
    @Id
    val id: UUID? = null,
    val name: String,
    val icon: String?,
    val color: String?,
    @Column("is_system")
    val isSystem: Boolean = true,
    @Column("created_at")
    val createdAt: Instant = Instant.now()
)
