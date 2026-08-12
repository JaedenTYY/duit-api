package com.duit.integrity

import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

@Component
class IdempotencyCleanupScheduler(
    private val repository: FinancialIdempotencyRepository,
    private val meterRegistry: MeterRegistry
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${app.integrity.idempotency-cleanup-interval:1h}")
    fun cleanup() {
        cleanupOnce().subscribe()
    }

    internal fun cleanupOnce(): Mono<Void> = repository.cleanupExpired(BATCH_SIZE)
        .doOnNext { removed ->
            meterRegistry.counter(
                "duit.integrity.idempotency.cleanup",
                "outcome", "success"
            ).increment(removed.toDouble())
        }
        .then()
        .doOnError {
            meterRegistry.counter(
                "duit.integrity.idempotency.cleanup",
                "outcome", "failure"
            ).increment()
            logger.warn("financial idempotency cleanup did not complete")
        }
        .onErrorResume { Mono.empty() }

    companion object {
        const val BATCH_SIZE = 500
    }
}
