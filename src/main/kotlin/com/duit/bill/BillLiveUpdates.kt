package com.duit.bill

import jakarta.annotation.PreDestroy
import kotlinx.coroutines.reactor.mono
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.ReactiveRedisMessageListenerContainer
import org.springframework.http.codec.ServerSentEvent
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.UUID

@Service
class BillLiveUpdates(
    private val bills: BillRepository,
    private val groups: SplitGroupRepository,
    private val redis: ReactiveStringRedisTemplate,
    connectionFactory: ReactiveRedisConnectionFactory
) {
    private val subscriptions = lazy { ReactiveRedisMessageListenerContainer(connectionFactory) }

    fun ownerEvents(userId: UUID, billId: UUID): Flux<ServerSentEvent<String>> =
        events(mono { if (bills.findByIdAndOwnerUserId(billId, userId) == null) throw BillNotFoundException() else billId })

    /** For everyone with the link. An event says only that something changed; the page asks for the bill itself. */
    fun guestEvents(shareToken: String): Flux<ServerSentEvent<String>> =
        events(mono { bills.findByShareToken(shareToken)?.id ?: throw GuestBillNotFoundException() })

    /** A group's page hears about every change to the group and to each of its bills. */
    fun groupOwnerEvents(userId: UUID, groupId: UUID): Flux<ServerSentEvent<String>> =
        events(mono { if (groups.findByIdAndOwnerUserId(groupId, userId) == null) throw BillNotFoundException() else groupId })

    fun groupGuestEvents(shareToken: String): Flux<ServerSentEvent<String>> =
        events(mono { groups.findByShareToken(shareToken)?.id ?: throw GuestBillNotFoundException() })

    private fun events(allowed: Mono<UUID>): Flux<ServerSentEvent<String>> =
        allowed
            .flatMap { id ->
                Mono.fromCallable { subscriptions.value }
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap { it.receiveLater(topic(id)) }
            }
            .flatMapMany { messages ->
                val refresh = ServerSentEvent.builder("refresh").event("bill-updated").build()
                messages.map { refresh }.startWith(refresh)
            }
            // Reconnecting re-authorizes access and forces an authoritative snapshot even after missed events.
            .take(Duration.ofSeconds(25))

    fun afterGuestMutation(shareToken: String): Mono<Void> =
        mono { bills.findByShareToken(shareToken) }
            .flatMap { bill -> publish(requireNotNull(bill.id)).then(Mono.justOrEmpty(bill.groupId).flatMap(::publish)) }
            .timeout(Duration.ofMillis(750))
            .onErrorComplete()
            .then()

    fun afterOwnerMutation(billId: UUID): Mono<Void> =
        publish(billId).then(
            mono { bills.findById(billId)?.groupId }
                .flatMap(::publish)
                .timeout(Duration.ofMillis(750))
                .onErrorComplete()
        )

    fun afterGroupMutation(groupId: UUID): Mono<Void> = publish(groupId)

    private fun publish(id: UUID): Mono<Void> =
        redis.convertAndSend(topic(id).topic, "refresh")
            .timeout(Duration.ofMillis(500))
            .onErrorComplete()
            .then()

    @PreDestroy
    fun close() {
        if (subscriptions.isInitialized()) subscriptions.value.destroy()
    }

    private fun topic(id: UUID) = ChannelTopic("duit:bill:updates:$id")
}
