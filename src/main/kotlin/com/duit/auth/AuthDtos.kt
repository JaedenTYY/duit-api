package com.duit.auth

import com.duit.privacy.LegalConfirmation
import com.duit.privacy.LegalLanguage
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
    val fullName: String,

    @field:NotBlank(message = "Agree to the Terms and Conditions to create an account")
    @field:Size(max = 16)
    @get:Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The version of the Terms the user agreed to. Must be the current one.")
    override val acceptedTermsVersion: String?,

    @field:NotBlank(message = "Confirm that you have read the Privacy Notice to create an account")
    @field:Size(max = 16)
    @get:Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The version of the Privacy Notice the user read. Must be the current one.")
    override val acknowledgedPrivacyVersion: String?,

    override val legalLanguage: LegalLanguage = LegalLanguage.en
) : LegalConfirmation

data class LoginRequest(
    @field:Email(message = "Must be a valid email address")
    @field:NotBlank(message = "Email is required")
    @field:JsonDeserialize(converter = EmailNormalizationConverter::class)
    val email: String,

    @field:NotBlank(message = "Password is required")
    val password: String
)

data class PasswordResetLinkRequest(
    @field:Email(message = "Must be a valid email address")
    @field:NotBlank(message = "Email is required")
    @field:JsonDeserialize(converter = EmailNormalizationConverter::class)
    val email: String
)

data class PasswordResetRequest(
    @field:NotBlank(message = "Reset link is required")
    @field:Size(max = 100, message = "Reset link is not valid")
    val token: String,

    // BCrypt reads at most 72 bytes.
    @field:NotBlank(message = "Password is required")
    @field:Size(min = 8, max = 72, message = "Password must be between 8 and 72 characters")
    val password: String
) {
    override fun toString() = "PasswordResetRequest(redacted)"
}

data class EmailConfirmationRequest(
    @field:NotBlank(message = "Confirmation link is required")
    @field:Size(max = 100, message = "Confirmation link is not valid")
    val token: String
) {
    override fun toString() = "EmailConfirmationRequest(redacted)"
}

// ── Response DTOs ───────────────────────────────────────────────────────────

enum class RegistrationStatus { signed_in, confirm_email, waiting }

data class RegistrationResponse(
    @field:Schema(description = "What the person does next. Only signed_in comes with a session.")
    val status: RegistrationStatus,
    val session: AuthResponse?
)

data class EmailConfirmationResponse(
    @field:Schema(description = "True when an approver still has to let this person in.")
    val waiting: Boolean
)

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
