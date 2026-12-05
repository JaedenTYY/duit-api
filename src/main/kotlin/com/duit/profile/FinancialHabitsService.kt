package com.duit.profile

import com.duit.privacy.DeletionGuard
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import java.util.UUID

@Service
class FinancialHabitsService(
    private val repository: FinancialHabitsRepository,
    private val deletionGuard: DeletionGuard
) {
    fun get(userId: UUID): Mono<FinancialHabitsStateResponse> =
        deletionGuard.ensureActive(userId)
            .then(repository.findByUserId(userId))
            .map(::FinancialHabitsStateResponse)
            .defaultIfEmpty(FinancialHabitsStateResponse(null))

    fun save(userId: UUID, request: SaveFinancialHabitsRequest): Mono<FinancialHabitsResponse> =
        deletionGuard.ensureActive(userId).then(repository.upsert(userId, request))
}
