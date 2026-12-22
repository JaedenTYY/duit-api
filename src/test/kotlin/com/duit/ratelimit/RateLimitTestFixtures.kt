package com.duit.ratelimit

import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant

/**
 * Produces a deterministic, non-production test value at runtime. Keeping a
 * credential-shaped literal out of source also exercises byte-length validation.
 */
internal fun testRateLimitKey(seed: String = "primary"): String =
    List(6) { "duit-test-$seed" }.joinToString("|")

internal class TrackingRateLimitStore(private val now: Instant) : RateLimitStore {
    private val leases = mutableMapOf<String, MutableSet<String>>()

    override fun consumeToken(
        key: String,
        policy: RateLimitPolicyProperties
    ): Mono<StoreRateDecision> = Mono.just(
        StoreRateDecision(true, policy.capacity - 1, Duration.ZERO, now.plus(policy.refillPeriod))
    )

    override fun peekToken(key: String, policy: RateLimitPolicyProperties) = consumeToken(key, policy)

    override fun dailyQuota(
        key: String,
        quota: Long,
        ttl: Duration,
        resetAt: Instant,
        consume: Boolean
    ): Mono<StoreQuotaDecision> = Mono.just(
        StoreQuotaDecision(true, quota, Duration.ZERO, resetAt)
    )

    override fun acquireLease(
        key: String,
        limit: Int,
        leaseDuration: Duration,
        ownerToken: String
    ): Mono<ConcurrencyDecision> = Mono.fromSupplier {
        synchronized(leases) {
            val owners = leases.getOrPut(key) { mutableSetOf() }
            if (owners.size >= limit) {
                ConcurrencyDecision(false, owners.size, Duration.ofSeconds(1))
            } else {
                owners.add(ownerToken)
                ConcurrencyDecision(true, owners.size, Duration.ZERO)
            }
        }
    }

    override fun releaseLease(key: String, ownerToken: String): Mono<Boolean> = Mono.fromSupplier {
        synchronized(leases) {
            val owners = leases[key] ?: return@fromSupplier false
            val removed = owners.remove(ownerToken)
            if (owners.isEmpty()) leases.remove(key)
            removed
        }
    }

    fun activeLeaseCount(): Int = synchronized(leases) { leases.values.sumOf { it.size } }
}
