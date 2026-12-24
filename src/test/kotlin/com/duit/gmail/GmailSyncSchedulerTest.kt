package com.duit.gmail

import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Duration
import java.util.UUID

class GmailSyncSchedulerTest {
    @Test
    fun `scheduled sync uses the same user budget as manual sync and skips a lease or a withdrawn permission`() {
        val candidate = UUID.randomUUID()
        val leased = UUID.randomUUID()
        val withdrawn = UUID.randomUUID()
        val interval = Duration.ofHours(1)
        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, candidate.toString())
        val repository = mockk<GmailRepository>()
        val service = mockk<GmailSyncService>()
        val rateLimits = mockk<RateLimitCoordinator>()
        val provider = mockk<GmailMessageProviderService>()
        val redis = mockk<ReactiveStringRedisTemplate>()
        val values = mockk<ReactiveValueOperations<String, String>>()
        every { provider.providerName } returns "google"
        every { repository.findScheduledSyncUsers() } returns Flux.just(candidate, leased, withdrawn)
        every { redis.opsForValue() } returns values
        every { values.setIfAbsent("duit:gmail:schedule:$candidate", "1", interval) } returns Mono.just(true)
        every { values.setIfAbsent("duit:gmail:schedule:$leased", "1", interval) } returns Mono.just(false)
        every { service.sync(candidate) } returns Mono.just(GmailSyncResponse(1, 1, 0, 0))
        every {
            rateLimits.protect<GmailSyncResponse>(RateLimitPolicyNames.GMAIL_SYNC, subject, any(), any())
        } answers { arg<() -> Mono<GmailSyncResponse>>(3)() }

        val consents = mockk<ConsentService>()
        every { consents.isGranted(any(), ConsentPurpose.gmail_import) } answers { Mono.just(firstArg<UUID>() != withdrawn) }

        val scheduler = GmailSyncScheduler(repository, service, rateLimits, provider, redis, consents, interval)
        StepVerifier.create(scheduler.syncDueAccounts()).verifyComplete()

        verify(exactly = 1) { service.sync(candidate) }
        verify(exactly = 0) { service.sync(leased) }
        verify(exactly = 0) { service.sync(withdrawn) }
    }
}
