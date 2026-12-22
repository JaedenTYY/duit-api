package com.duit.ratelimit

import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

data class RateLimitSubject(
    val type: String,
    val canonicalValue: String
)

data class RateLimitCheck(
    val policyName: String,
    val subject: RateLimitSubject
)

data class ConsumedRateLimitPermit internal constructor(
    val policyName: String,
    val subject: RateLimitSubject
)

data class RateLimitDecision(
    val allowed: Boolean,
    val policyName: String,
    val effectiveLimit: Long,
    val remaining: Long?,
    val retryAfter: Duration,
    val resetAt: Instant?
)

/** [nextAt] is set only while the short-term limit is used up: when the next one is allowed. */
data class RateLimitAllowance(
    val dayLimit: Long,
    val dayLeft: Long,
    val dayResetsAt: Instant,
    val nextAt: Instant?
)

data class QuotaDecision(
    val allowed: Boolean,
    val policyName: String,
    val effectiveLimit: Long,
    val remaining: Long,
    val retryAfter: Duration,
    val resetAt: Instant
)

data class ConcurrencyDecision(
    val acquired: Boolean,
    val activeLeases: Int,
    val retryAfter: Duration
)

data class AcquiredLease(
    val key: String,
    val ownerToken: String,
    val policyName: String
)

class ProtectedRateLimitOperation internal constructor(
    internal val leases: List<AcquiredLease>,
    internal val policyName: String,
    internal val measured: Boolean
) {
    internal val completed = AtomicBoolean(false)
}

enum class LimitDenialKind {
    RATE,
    QUOTA,
    CONCURRENCY
}

class RateLimitDeniedException(
    val kind: LimitDenialKind,
    val decision: RateLimitDecision
) : RuntimeException("Request denied by operational protection policy")

class RateLimitServiceUnavailableException(
    val policyName: String,
    cause: Throwable
) : RuntimeException("Rate-limit infrastructure unavailable", cause)

class RateLimitConfigurationException(message: String) : IllegalStateException(message)

object RateLimitPolicyNames {
    const val LOGIN_IP = "auth-login-ip"
    const val LOGIN_IDENTITY = "auth-login-identity"
    const val REGISTER_IP = "auth-register-ip"
    const val REGISTER_IDENTITY = "auth-register-identity"
    const val PASSWORD_RESET_IP = "auth-password-reset-ip"
    const val PASSWORD_RESET_EMAIL = "auth-password-reset-email"
    const val REFRESH_IP = "auth-refresh-ip"
    const val REFRESH_SESSION = "auth-refresh-session"
    const val LOGOUT_IP = "auth-logout-ip"
    const val RECEIPT_PROCESSING = "receipt-processing"
    const val STATEMENT_PROCESSING = "statement-processing"
    const val INSIGHT_GENERATION = "insight-generation"
    const val GMAIL_SYNC = "gmail-sync"
    const val MERCHANT_SEMANTIC = "merchant-semantic"
    const val DRIVE_RECEIPT = "drive-receipt"
    const val GUEST_READ_IP = "guest-read-ip"
    const val GUEST_READ_TOKEN_IP = "guest-read-token-ip"
    const val GUEST_WRITE_IP = "guest-write-ip"
    const val GUEST_WRITE_TOKEN_IP = "guest-write-token-ip"
    const val AUTHENTICATED_FALLBACK = "authenticated-fallback"
    const val PRIVACY_EXPORT_USER = "privacy-export-user"
    const val PRIVACY_DELETE_USER_IP = "privacy-delete-user-ip"
    const val GMAIL_DISCONNECT_USER = "gmail-disconnect-user"

    val REQUIRED_BUILT_INS = setOf(
        LOGIN_IP,
        LOGIN_IDENTITY,
        REGISTER_IP,
        REGISTER_IDENTITY,
        PASSWORD_RESET_IP,
        PASSWORD_RESET_EMAIL,
        REFRESH_IP,
        REFRESH_SESSION,
        LOGOUT_IP,
        RECEIPT_PROCESSING,
        STATEMENT_PROCESSING,
        INSIGHT_GENERATION,
        GMAIL_SYNC,
        MERCHANT_SEMANTIC,
        DRIVE_RECEIPT,
        GUEST_READ_IP,
        GUEST_READ_TOKEN_IP,
        GUEST_WRITE_IP,
        GUEST_WRITE_TOKEN_IP,
        AUTHENTICATED_FALLBACK,
        PRIVACY_EXPORT_USER,
        PRIVACY_DELETE_USER_IP,
        GMAIL_DISCONNECT_USER
    )
}

object RateLimitSubjectTypes {
    const val IP = "ip"
    const val EMAIL_AND_IP = "email-and-ip"
    const val EMAIL = "email"
    const val USER = "user"
    const val USER_AND_RESOURCE = "user-and-resource"
    const val REFRESH_SESSION = "refresh-session"
    const val GUEST_TOKEN_AND_IP = "guest-token-and-ip"
    const val GLOBAL = "global"
}
