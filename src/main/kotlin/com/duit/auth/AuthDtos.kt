package com.duit.auth

import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

// ── Request DTOs ────────────────────────────────────────────────────────────

data class RegisterRequest(
    @field:Email(message = "Must be a valid email address")
    @field:NotBlank(message = "Email is required")
    @field:JsonDeserialize(converter = EmailNormalizationConverter::class)
    val email: String,

    @field:NotBlank(message = "Password is required")
    @field:Size(min = 8, message = "Password must be at least 8 characters")
    val password: String,

    @field:NotBlank(message = "Full name is required")
    @field:Size(max = 255, message = "Full name is too long")
    val fullName: String
)

data class LoginRequest(
    @field:Email(message = "Must be a valid email address")
    @field:NotBlank(message = "Email is required")
    @field:JsonDeserialize(converter = EmailNormalizationConverter::class)
    val email: String,

    @field:NotBlank(message = "Password is required")
    val password: String
)

// ── Response DTOs ───────────────────────────────────────────────────────────

data class AuthResponse(
    val token: String,
    val user: UserResponse,
    val expiresAt: Instant
)

data class UserResponse(
    val id: UUID,
    val email: String,
    val fullName: String,
    val preferredCurrency: String,
    val createdAt: Instant
)
