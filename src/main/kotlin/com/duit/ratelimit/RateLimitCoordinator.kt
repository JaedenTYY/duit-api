package com.duit.ratelimit

import kotlinx.coroutines.reactor.awaitSingle
import com.duit.provider.boundProviderOperation
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

@Component
class RateLimitCoordinator(
    private val properties: RateLimitProperties,
    private val identityHasher: RateLimitIdentityHasher,
    private val store: RateLimitStore,
    private val metrics: RateLimitMetrics,
    private val clock: Clock
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun check(policyName: String, subject: RateLimitSubject): Mono<RateLimitDecision> {
        if (!properties.enabled) return Mono.just(disabledDecision(policyName))
        properties.validateSubject(policyName, subject)
        val policy = properties.policy(policyName)
        val key = identityHasher.redisIdentity(policyName, subject)
        return store.consumeToken(key, policy)
            .map { stored ->
                RateLimitDecision(
                    allowed = stored.allowed,
                    policyName = policyName,
                    effectiveLimit = policy.capacity,
                    remaining = stored.remaining,
                    retryAfter = stored.retryAfter,
                    resetAt = stored.resetAt
                ).also {
                    metrics.rate(
                        policyName,
                        if (stored.allowed) OUTCOME_ALLOWED else OUTCOME_DENIED,
                        stored.retryAfter
                    )
                }
            }
            .onErrorResume { error ->
                metrics.rate(policyName, OUTCOME_UNAVAILABLE)
                handleUnavailable(policyName, policy, error, disabledDecision(policyName))
            }
    }

    /** What [subject] has left under [policyName], without using any of it. Empty when there is no daily limit to show. */
    fun allowance(policyName: String, subject: RateLimitSubject): Mono<RateLimitAllowance> {
        if (!properties.enabled) return Mono.empty()
        properties.validateSubject(policyName, subject)
        val policy = properties.policy(policyName)
        val quota = policy.dailyQuota ?: return Mono.empty()
        val key = identityHasher.redisIdentity(policyName, subject)
        val window = utcQuotaWindow()
        return Mono.zip(
            store.peekToken(key, policy),
            store.dailyQuota(key, quota, window.ttl, window.resetAt, consume = false)
        ) { bucket, day ->
            RateLimitAllowance(
                dayLimit = quota,
                dayLeft = day.remaining,
                dayResetsAt = window.resetAt,
                nextAt = if (bucket.allowed) null else clock.instant().plus(bucket.retryAfter)
            )
        }.onErrorMap { RateLimitServiceUnavailableException(policyName, it) }
    }

    fun checkAll(checks: List<RateLimitCheck>): Mono<RateLimitDecision> {
        require(checks.isNotEmpty()) { "At least one rate-limit check is required" }
        return Flux.fromIterable(checks)
            .concatMap { item -> check(item.policyName, item.subject) }
            .collectList()
            .map(::combineDecisions)
    }

    /**
     * [refundWhen] gives the rate token back when the operation fails for a reason that is not the
     * caller's doing, such as an outside provider being down. The daily quota stays spent, so a
     * failing provider still cannot be retried without limit.
     */
    fun <T : Any> protect(
        policyName: String,
        subject: RateLimitSubject,
        refundWhen: (Throwable) -> Boolean = { false },
        operation: () -> Mono<T>
    ): Mono<T> {
        if (!properties.enabled) return boundProviderOperation(policyName, Mono.defer(operation))
        properties.validateSubject(policyName, subject)
        val policy = properties.policy(policyName)
        val key = identityHasher.redisIdentity(policyName, subject)
        return check(policyName, subject)
            .flatMap { rate ->
                if (!rate.allowed) Mono.error(denied(LimitDenialKind.RATE, rate))
                else protectAfterRate(policyName, policy, key, operation)
                    .onErrorResume({ refundWhen(it) }) { error ->
                        store.refundToken(key, policy).onErrorResume { Mono.empty() }.then(Mono.error(error))
                    }
            }
    }

    suspend fun <T : Any> protectSuspend(
        policyName: String,
        subject: RateLimitSubject,
        operation: suspend () -> T
    ): T = protect(policyName, subject) {
        kotlinx.coroutines.reactor.mono { operation() }
    }.awaitSingle()

    fun requireConsumedPermit(
        exchange: ServerWebExchange,
        policyName: String,
        subject: RateLimitSubject
    ): ConsumedRateLimitPermit {
        if (!properties.enabled) return ConsumedRateLimitPermit(policyName, subject)
        properties.validateSubject(policyName, subject)
        return consumedPermits(exchange)
            .firstOrNull { it.policyName == policyName && it.subject == subject }
            ?: throw RateLimitConfigurationException(
                "Required pre-body rate-limit decision is missing"
            )
    }

    fun recordConsumedPermit(
        exchange: ServerWebExchange,
        permit: ConsumedRateLimitPermit
    ) {
        consumedPermits(exchange).add(permit)
    }

    fun <T : Any> protectAfterRateCheck(
        permit: ConsumedRateLimitPermit,
        operation: () -> Mono<T>
    ): Mono<T> {
        if (!properties.enabled) return boundProviderOperation(permit.policyName, Mono.defer(operation))
        properties.validateSubject(permit.policyName, permit.subject)
        val policy = properties.policy(permit.policyName)
        val key = identityHasher.redisIdentity(permit.policyName, permit.subject)
        return protectAfterRate(permit.policyName, policy, key, operation)
    }

    fun beginAfterRateCheck(
        permit: ConsumedRateLimitPermit
    ): Mono<ProtectedRateLimitOperation> {
        if (!properties.enabled) {
            return Mono.just(
                ProtectedRateLimitOperation(emptyList(), permit.policyName, measured = false)
            )
        }
        properties.validateSubject(permit.policyName, permit.subject)
        val policy = properties.policy(permit.policyName)
        val key = identityHasher.redisIdentity(permit.policyName, permit.subject)
        return beginProtectedOperation(permit.policyName, policy, key)
    }

    fun completeProtectedOperation(operation: ProtectedRateLimitOperation): Mono<Void> {
        if (!operation.completed.compareAndSet(false, true)) return Mono.empty()
        return releaseLeases(operation.leases)
            .doFinally {
                if (operation.measured) {
                    metrics.protectedOperationFinished(operation.policyName)
                }
            }
    }

    fun <T : Any> protectResponseBody(
        operation: ProtectedRateLimitOperation,
        body: () -> Flux<T>
    ): Flux<T> = Flux.usingWhen(
        Mono.just(operation),
        { Flux.defer(body) },
        ::completeProtectedOperation,
        { protected, _ -> completeProtectedOperation(protected) },
        ::completeProtectedOperation
    )

    suspend fun <T : Any> protectAfterRateCheckSuspend(
        permit: ConsumedRateLimitPermit,
        operation: suspend () -> T
    ): T = protectAfterRateCheck(permit) {
        kotlinx.coroutines.reactor.mono { operation() }
    }.awaitSingle()

    private fun <T : Any> protectAfterRate(
        policyName: String,
        policy: RateLimitPolicyProperties,
        key: String,
        operation: () -> Mono<T>
    ): Mono<T> =
        beginProtectedOperation(policyName, policy, key)
            .flatMap { protected ->
                Mono.usingWhen(
                    Mono.just(protected),
                    { boundProviderOperation(policyName, Mono.defer(operation)) },
                    ::completeProtectedOperation,
                    { operationState, _ -> completeProtectedOperation(operationState) },
                    ::completeProtectedOperation
                )
            }

    private fun beginProtectedOperation(
        policyName: String,
        policy: RateLimitPolicyProperties,
        key: String
    ): Mono<ProtectedRateLimitOperation> =
        previewQuota(policyName, policy, key)
            .flatMap { quota ->
                if (!quota.allowed) {
                    Mono.error(denied(LimitDenialKind.QUOTA, quota.toRateDecision()))
                } else {
                    acquireLeases(policyName, policy, key)
                        .flatMap { leases ->
                            consumeQuota(policyName, policy, key)
                                .then(Mono.fromSupplier {
                                    metrics.protectedOperationStarted(policyName)
                                    ProtectedRateLimitOperation(leases, policyName, measured = true)
                                })
                                .onErrorResume { error ->
                                    releaseLeases(leases).then(Mono.error(error))
                                }
                        }
                }
            }

    private fun previewQuota(
        policyName: String,
        policy: RateLimitPolicyProperties,
        key: String
    ): Mono<QuotaDecision> {
        val quota = policy.dailyQuota ?: return Mono.just(noQuotaDecision(policyName))
        val window = utcQuotaWindow()
        return store.dailyQuota(key, quota, window.ttl, window.resetAt, consume = false)
            .map {
                it.toDecision(policyName, quota).also { decision ->
                    if (!decision.allowed) metrics.quota(policyName, OUTCOME_DENIED)
                }
            }
            .onErrorResume { error ->
                metrics.quota(policyName, OUTCOME_UNAVAILABLE)
                handleUnavailable(policyName, policy, error, noQuotaDecision(policyName))
            }
    }

    private fun consumeQuota(
        policyName: String,
        policy: RateLimitPolicyProperties,
        key: String
    ): Mono<Void> {
        val quota = policy.dailyQuota ?: return Mono.empty()
        val window = utcQuotaWindow()
        return store.dailyQuota(key, quota, window.ttl, window.resetAt, consume = true)
            .flatMap<Void> { stored ->
                val decision = stored.toDecision(policyName, quota)
                metrics.quota(
                    policyName,
                    if (decision.allowed) OUTCOME_ALLOWED else OUTCOME_DENIED
                )
                if (decision.allowed) Mono.empty()
                else Mono.error<Void>(denied(LimitDenialKind.QUOTA, decision.toRateDecision()))
            }
            .onErrorResume { error ->
                if (error is RateLimitDeniedException) {
                    Mono.error(error)
                } else {
                    metrics.quota(policyName, OUTCOME_UNAVAILABLE)
                    handleUnavailable(policyName, policy, error, Unit).then()
                }
            }
    }

    private fun acquireLeases(
        policyName: String,
        policy: RateLimitPolicyProperties,
        key: String
    ): Mono<List<AcquiredLease>> {
        val requests = buildList {
            policy.concurrencyLimit?.let { add(LeaseRequest("$key:user", it)) }
            policy.globalConcurrencyLimit?.let { limit ->
                val globalKey = identityHasher.redisIdentity(
                    policyName,
                    RateLimitSubject(RateLimitSubjectTypes.GLOBAL, "global")
                )
                add(LeaseRequest("$globalKey:global", limit))
            }
        }
        if (requests.isEmpty()) return Mono.just(emptyList())

        return acquireSequentially(policyName, policy, requests, emptyList())
    }

    private fun acquireSequentially(
        policyName: String,
        policy: RateLimitPolicyProperties,
        requests: List<LeaseRequest>,
        acquired: List<AcquiredLease>
    ): Mono<List<AcquiredLease>> {
        val request = requests.firstOrNull() ?: return Mono.just(acquired)
        val owner = UUID.randomUUID().toString()
        return store.acquireLease(
            request.key,
            request.limit,
            policy.concurrencyLeaseDuration,
            owner
        ).flatMap { decision ->
            if (!decision.acquired) {
                metrics.lease(policyName, OUTCOME_DENIED)
                releaseLeases(acquired).then(
                    Mono.error(
                        denied(
                            LimitDenialKind.CONCURRENCY,
                            RateLimitDecision(
                                allowed = false,
                                policyName = policyName,
                                effectiveLimit = request.limit.toLong(),
                                remaining = 0,
                                retryAfter = decision.retryAfter,
                                resetAt = clock.instant().plus(decision.retryAfter)
                            )
                        )
                    )
                )
            } else {
                metrics.lease(policyName, OUTCOME_ALLOWED)
                val lease = AcquiredLease(request.key, owner, policyName)
                acquireSequentially(policyName, policy, requests.drop(1), acquired + lease)
            }
        }.onErrorResume { error ->
            if (error is RateLimitDeniedException) {
                Mono.error(error)
            } else {
                metrics.lease(policyName, OUTCOME_UNAVAILABLE)
                releaseLeases(acquired).then(
                    handleUnavailable(policyName, policy, error, emptyList())
                )
            }
        }
    }

    private fun releaseLeases(leases: List<AcquiredLease>): Mono<Void> =
        Flux.fromIterable(leases.asReversed())
            .concatMap { lease ->
                store.releaseLease(lease.key, lease.ownerToken)
                    .onErrorResume { error ->
                        logger.warn(
                            "concurrency lease release failed policy={}",
                            lease.policyName,
                            error
                        )
                        Mono.empty()
                    }
            }
            .then()

    private fun utcQuotaWindow(): QuotaWindow {
        val now = clock.instant()
        val resetAt = ZonedDateTime.ofInstant(now, ZoneOffset.UTC)
            .toLocalDate()
            .plusDays(1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
        return QuotaWindow(resetAt, Duration.between(now, resetAt).coerceAtLeast(Duration.ofMillis(1)))
    }

    private fun denied(kind: LimitDenialKind, decision: RateLimitDecision) =
        RateLimitDeniedException(kind, decision)

    private fun disabledDecision(policyName: String) = RateLimitDecision(
        allowed = true,
        policyName = policyName,
        effectiveLimit = Long.MAX_VALUE,
        remaining = null,
        retryAfter = Duration.ZERO,
        resetAt = null
    )

    private fun noQuotaDecision(policyName: String) = QuotaDecision(
        allowed = true,
        policyName = policyName,
        effectiveLimit = Long.MAX_VALUE,
        remaining = Long.MAX_VALUE,
        retryAfter = Duration.ZERO,
        resetAt = Instant.MAX
    )

    private fun <T : Any> handleUnavailable(
        policyName: String,
        policy: RateLimitPolicyProperties,
        error: Throwable,
        failOpenValue: T
    ): Mono<T> =
        if (policy.failureMode == RateLimitFailureMode.FAIL_OPEN) {
            logger.warn("rate-limit infrastructure unavailable; failing open policy={}", policyName)
            Mono.justOrEmpty(failOpenValue)
        } else {
            Mono.error(RateLimitServiceUnavailableException(policyName, error))
        }

    private fun combineDecisions(decisions: List<RateLimitDecision>): RateLimitDecision {
        val denied = decisions.filterNot { it.allowed }
        if (denied.isEmpty()) {
            return RateLimitDecision(
                allowed = true,
                policyName = COMBINED_POLICY,
                effectiveLimit = Long.MAX_VALUE,
                remaining = null,
                retryAfter = Duration.ZERO,
                resetAt = null
            )
        }
        return RateLimitDecision(
            allowed = false,
            policyName = COMBINED_POLICY,
            effectiveLimit = Long.MAX_VALUE,
            remaining = null,
            retryAfter = denied.maxOf { it.retryAfter },
            resetAt = null
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun consumedPermits(exchange: ServerWebExchange): MutableList<ConsumedRateLimitPermit> =
        exchange.attributes.computeIfAbsent(CONSUMED_PERMITS_ATTRIBUTE) { mutableListOf<ConsumedRateLimitPermit>() }
            as MutableList<ConsumedRateLimitPermit>

    private fun StoreQuotaDecision.toDecision(policyName: String, quota: Long) =
        QuotaDecision(allowed, policyName, quota, remaining, retryAfter, resetAt)

    private fun QuotaDecision.toRateDecision() =
        RateLimitDecision(allowed, policyName, effectiveLimit, remaining, retryAfter, resetAt)

    private data class LeaseRequest(val key: String, val limit: Int)
    private data class QuotaWindow(val resetAt: Instant, val ttl: Duration)

    companion object {
        private const val OUTCOME_ALLOWED = "allowed"
        private const val OUTCOME_DENIED = "denied"
        private const val OUTCOME_UNAVAILABLE = "unavailable"
        private const val COMBINED_POLICY = "combined"
        private const val CONSUMED_PERMITS_ATTRIBUTE =
            "com.duit.ratelimit.consumed-permits"
    }
}
