package com.duit.user

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant
import java.util.UUID

@Table("users")
data class User(
    @Id
    val id: UUID? = null,
    val email: String,
    @Column("password_hash")
    val passwordHash: String,
    @Column("full_name")
    val fullName: String,
    @Column("preferred_currency")
    val preferredCurrency: String = "MYR",
    @Column("is_active")
    val isActive: Boolean = true,
    @Column("email_confirmed_at")
    val emailConfirmedAt: Instant? = null,
    /** Null until an approver lets this person in. Nobody signs in without it. */
    @Column("approved_at")
    val approvedAt: Instant? = null,
    @Column("created_at")
    val createdAt: Instant = Instant.now(),
    @Column("updated_at")
    val updatedAt: Instant = Instant.now()
)
