package com.duit.auth

import java.time.Instant
import java.util.UUID

data class RefreshTokenMaterial(
    val rawToken: String,
    val familyKey: String,
    val tokenDigest: String
)

data class RefreshSessionResult(
    val auth: AuthResponse,
    val refreshToken: String,
    val refreshExpiresAt: Instant
)

data class RefreshRotationResult(
    val outcome: RefreshRotationOutcome,
    val userId: UUID?,
    val encryptedSuccessor: String?,
    val idleExpiresAt: Instant?,
    val absoluteExpiresAt: Instant?
)

enum class RefreshRotationOutcome {
    ROTATED,
    DUPLICATE,
    INVALID,
    EXPIRED,
    REPLAY,
    REVOKED
}

enum class RefreshFailureReason {
    INVALID,
    EXPIRED,
    REPLAY,
    REVOKED,
    UNAVAILABLE
}

class InvalidRefreshSessionException(
    val reason: RefreshFailureReason
) : RuntimeException("Refresh session is unavailable")

class RefreshSessionUnavailableException(cause: Throwable) :
    RuntimeException("Refresh-session storage is unavailable", cause)

class RefreshSessionLimitException : RuntimeException("Maximum active browser sessions reached")
class DeletedUserSessionException : RuntimeException("Account is unavailable")
class AccountSessionRevocationException(message: String) : RuntimeException(message)
