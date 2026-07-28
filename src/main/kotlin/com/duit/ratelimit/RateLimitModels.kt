package com.duit.ratelimit

import java.time.Duration
import java.time.Instant

data class RateLimitSubject(
    val type: String,
    val canonicalValue: String
)

data class RateLimitDecision(
    val allowed: Boolean,
    val policyName: String,
    val effectiveLimit: Long,
    val remaining: Long?,
    val retryAfter: Duration,
    val resetAt: Instant?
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
