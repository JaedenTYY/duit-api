package com.duit.privacy

import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.util.UUID

@Component
class DeletionGuard(
    private val markerStore: DeletionMarkerStore
) {
    fun ensureActive(userId: UUID): Mono<Void> =
        markerStore.isMarked(userId).flatMap { marked ->
            if (marked) Mono.error(AccountDeletionInProgressException()) else Mono.empty()
        }

    suspend fun ensureActiveSuspend(userId: UUID) {
        ensureActive(userId).thenReturn(Unit).awaitSingle()
    }
}
