package com.duit.gmail

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Mono
import java.util.UUID

@Service
class GmailExtractionPersistenceService(
    private val repository: GmailRepository
) {
    @Transactional
    fun persistIfConnected(
        userId: UUID,
        message: GmailMessage,
        parsed: ParsedEmailReceipt,
        suggestedCategoryId: UUID?,
        confidence: String?
    ): Mono<Boolean> = repository.findConnectionForUpdate(userId)
        .filter { it.status == GmailConnectionStatus.connected }
        .switchIfEmpty(Mono.error(GmailConnectionException("Gmail was disconnected during sync")))
        .flatMap {
            repository.insertExtraction(
                userId,
                message,
                parsed,
                suggestedCategoryId,
                confidence
            )
        }
}
