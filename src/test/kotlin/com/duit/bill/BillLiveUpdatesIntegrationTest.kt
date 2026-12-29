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
        val groups = mockk<SplitGroupRepository>()
        val group = UUID.randomUUID()
        coEvery { repository.findById(bill) } returns mockk { every { groupId } returns group }
        coEvery { repository.findByIdAndOwnerUserId(bill, user) } returns mockk()
        coEvery { repository.findByIdAndOwnerUserId(bill, other) } returns null
        val connection = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379))
        connection.afterPropertiesSet()
        val template = ReactiveStringRedisTemplate(connection)
        val listener = BillLiveUpdates(repository, groups, template, connection)
        val publisher = BillLiveUpdates(repository, groups, template, connection)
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
            coEvery { repository.findByShareToken("link") } returns mockk { every { id } returns bill; every { groupId } returns group }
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

            // A group's page hears about a change to any of its bills, from its owner or from a friend with the link.
            coEvery { groups.findByIdAndOwnerUserId(group, user) } returns mockk()
            coEvery { groups.findByIdAndOwnerUserId(group, other) } returns null
            coEvery { groups.findByShareToken("trip") } returns mockk { every { id } returns group }
            StepVerifier.create(listener.groupOwnerEvents(other, group))
                .expectError(BillNotFoundException::class.java)
                .verify(Duration.ofSeconds(2))
            for ((page, change) in listOf(
                listener.groupOwnerEvents(user, group) to publisher.afterOwnerMutation(bill),
                listener.groupGuestEvents("trip") to publisher.afterGuestMutation("link"),
                listener.groupGuestEvents("trip") to publisher.afterGroupMutation(group)
            )) {
                val trip = page.take(2).publish().refCount(2)
                StepVerifier.create(Flux.merge(trip, trip.next().then(change).thenMany(Flux.empty<ServerSentEvent<String>>())))
                    .expectNextCount(2)
                    .expectComplete()
                    .verify(Duration.ofSeconds(2))
            }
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
