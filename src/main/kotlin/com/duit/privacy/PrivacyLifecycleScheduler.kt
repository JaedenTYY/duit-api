package com.duit.privacy

import com.duit.ratelimit.RateLimitIdentityHasher
import com.duit.ratelimit.RateLimitStore
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import reactor.core.publisher.Mono
import java.time.Clock
import java.util.UUID

@Component
@ConditionalOnProperty(prefix = "app.rate-limit", name = ["enabled"], havingValue = "true")
class PrivacyLifecycleScheduler(
    private val exportService: PrivacyExportService,
    private val deletionRepository: AccountDeletionRepository,
    private val rateLimitStore: RateLimitStore,
    identityHasher: RateLimitIdentityHasher,
    private val properties: PrivacyProperties,
    private val clock: Clock
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val leaseKey = identityHasher.redisIdentity(
        "privacy-lifecycle-cleanup",
        RateLimitSubject(RateLimitSubjectTypes.GLOBAL, "privacy-lifecycle")
    )

    @Scheduled(fixedDelayString = "\${app.privacy.lifecycle-cleanup-interval:1h}")
    fun cleanup() {
        val owner = UUID.randomUUID().toString()
        rateLimitStore.acquireLease(leaseKey, 1, properties.deletionLeaseDuration, owner)
            .flatMap { lease ->
                if (!lease.acquired) Mono.empty()
                else Mono.usingWhen(
                    Mono.just(owner),
                    {
                        exportService.cleanupStaleFiles()
                            .then(
                                deletionRepository.deleteExpiredGuestBills(
                                    clock.instant().minus(properties.guestBillRetention)
                                )
                            )
                            .then()
                    },
                    { rateLimitStore.releaseLease(leaseKey, it).then() },
                    { token, _ -> rateLimitStore.releaseLease(leaseKey, token).then() },
                    { rateLimitStore.releaseLease(leaseKey, it).then() }
                )
            }
            .doOnError { logger.warn("privacy lifecycle cleanup did not complete") }
            .onErrorResume { Mono.empty() }
            .subscribe()
    }
}
