package com.duit.auth

import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import io.swagger.v3.oas.annotations.media.Schema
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
    @field:Size(min = 1, max = 255, message = "Full name must be between 1 and 255 characters")
    @get:Schema(minLength = 1, maxLength = 255)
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
    @field:Schema(description = "Short-lived JWT access token. Clients must keep it in memory only.")
    val token: String,
    val user: UserResponse,
    @field:Schema(description = "Nominal JWT expiry. This does not include validation clock skew.")
    val expiresAt: Instant
)

data class UserResponse(
    val id: UUID,
    val email: String,
    val fullName: String,
    val preferredCurrency: String,
    val createdAt: Instant
)
