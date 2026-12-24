package com.duit.gmail

import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.time.Duration

@Component
@ConditionalOnProperty(prefix = "gmail", name = ["scheduled-sync-enabled"], havingValue = "true")
class GmailSyncScheduler(
    private val repository: GmailRepository,
    private val syncService: GmailSyncService,
    private val rateLimits: RateLimitCoordinator,
    private val provider: GmailMessageProviderService,
    private val redis: ReactiveStringRedisTemplate,
    private val consents: ConsentService,
    @param:Value("\${gmail.scheduled-sync-interval:1h}") private val interval: Duration
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(interval in Duration.ofMinutes(30)..Duration.ofDays(1)) {
            "gmail.scheduled-sync-interval must be between 30 minutes and one day"
        }
    }

    // Spring subscribes to the cold publisher on each tick and waits for fixed-delay runs.
    @Scheduled(fixedDelayString = "\${gmail.scheduled-sync-interval:1h}")
    fun syncDueAccounts(): Mono<Void> = Mono.defer {
        if (provider.providerName != "google") return@defer Mono.empty()
        repository.findScheduledSyncUsers()
            .filterWhen { consents.isGranted(it, ConsentPurpose.gmail_import) }
            .flatMap({ userId ->
                redis.opsForValue().setIfAbsent("duit:gmail:schedule:$userId", "1", interval)
                    .filter { it }
                    .flatMap {
                        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
                        rateLimits.protect(RateLimitPolicyNames.GMAIL_SYNC, subject) { syncService.sync(userId) }
                    }
                    .onErrorResume {
                        logger.warn("Scheduled Gmail acquisition did not complete for a due account")
                        Mono.empty()
                    }
            }, 2)
            .then()
    }
}
