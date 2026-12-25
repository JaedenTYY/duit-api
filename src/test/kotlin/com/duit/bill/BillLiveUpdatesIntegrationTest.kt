package com.duit.bill

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.codec.ServerSentEvent
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import java.time.Duration
import java.util.UUID

@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class BillLiveUpdatesIntegrationTest {
    @Test
    fun `owner and guests receive initial snapshot signal and updates across instances within two seconds`() {
        val user = UUID.randomUUID()
        val bill = UUID.randomUUID()
        val other = UUID.randomUUID()
        val repository = mockk<BillRepository>()
        coEvery { repository.findByIdAndOwnerUserId(bill, user) } returns mockk()
        coEvery { repository.findByIdAndOwnerUserId(bill, other) } returns null
        val connection = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379))
        connection.afterPropertiesSet()
        val template = ReactiveStringRedisTemplate(connection)
        val listener = BillLiveUpdates(repository, template, connection)
        val publisher = BillLiveUpdates(repository, template, connection)
        try {
            StepVerifier.create(listener.ownerEvents(other, bill))
                .expectError(BillNotFoundException::class.java)
                .verify(Duration.ofSeconds(2))
            val events = listener.ownerEvents(user, bill).take(2).publish().refCount(2)
            val afterConnected = events.next().then(publisher.afterOwnerMutation(bill))
            StepVerifier.create(Flux.merge(events, afterConnected.thenMany(Flux.empty<ServerSentEvent<String>>())))
                .expectNextMatches { it.event() == "bill-updated" && it.data() == "refresh" }
                .expectNextMatches { it.event() == "bill-updated" && it.data() == "refresh" }
                .expectComplete()
                .verify(Duration.ofSeconds(2))
            StepVerifier.create(listener.ownerEvents(user, bill).next())
                .expectNextMatches { it.data() == "refresh" }
                .expectComplete()
                .verify(Duration.ofSeconds(2))

            // Guests hear about each other's taps through the link, and a wrong link hears nothing.
            coEvery { repository.findByShareToken("link") } returns mockk { every { id } returns bill }
            coEvery { repository.findByShareToken("wrong") } returns null
            StepVerifier.create(listener.guestEvents("wrong"))
                .expectError(GuestBillNotFoundException::class.java)
                .verify(Duration.ofSeconds(2))
            val guests = listener.guestEvents("link").take(2).publish().refCount(2)
            val tapped = guests.next().then(publisher.afterGuestMutation("link"))
            StepVerifier.create(Flux.merge(guests, tapped.thenMany(Flux.empty<ServerSentEvent<String>>())))
                .expectNextCount(2)
                .expectComplete()
                .verify(Duration.ofSeconds(2))
        } finally {
            publisher.close()
            listener.close()
            connection.destroy()
        }
    }

    companion object {
        @Container
        @JvmStatic
        val redis = GenericContainer<Nothing>(DockerImageName.parse("redis:7.2-alpine")).apply {
            withExposedPorts(6379)
        }
    }
}
