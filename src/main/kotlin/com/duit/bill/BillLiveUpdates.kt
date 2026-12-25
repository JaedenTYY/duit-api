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
    private val redis: ReactiveStringRedisTemplate,
    connectionFactory: ReactiveRedisConnectionFactory
) {
    private val subscriptions = lazy { ReactiveRedisMessageListenerContainer(connectionFactory) }

    fun ownerEvents(userId: UUID, billId: UUID): Flux<ServerSentEvent<String>> =
        events(mono { if (bills.findByIdAndOwnerUserId(billId, userId) == null) throw BillNotFoundException() else billId })

    /** For everyone with the link. An event says only that something changed; the page asks for the bill itself. */
    fun guestEvents(shareToken: String): Flux<ServerSentEvent<String>> =
        events(mono { bills.findByShareToken(shareToken)?.id ?: throw GuestBillNotFoundException() })

    private fun events(allowedBill: Mono<UUID>): Flux<ServerSentEvent<String>> =
        allowedBill
            .flatMap { billId ->
                Mono.fromCallable { subscriptions.value }
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap { it.receiveLater(topic(billId)) }
            }
            .flatMapMany { messages ->
                val refresh = ServerSentEvent.builder("refresh").event("bill-updated").build()
                messages.map { refresh }.startWith(refresh)
            }
            // Reconnecting re-authorizes access and forces an authoritative snapshot even after missed events.
            .take(Duration.ofSeconds(25))

    fun afterGuestMutation(shareToken: String): Mono<Void> =
        mono { bills.findByShareToken(shareToken)?.id }
            .flatMap(::afterOwnerMutation)
            .timeout(Duration.ofMillis(750))
            .onErrorComplete()
            .then()

    fun afterOwnerMutation(billId: UUID): Mono<Void> =
        redis.convertAndSend(topic(billId).topic, "refresh")
            .timeout(Duration.ofMillis(500))
            .onErrorComplete()
            .then()

    @PreDestroy
    fun close() {
        if (subscriptions.isInitialized()) subscriptions.value.destroy()
    }

    private fun topic(billId: UUID) = ChannelTopic("duit:bill:updates:$billId")
}
