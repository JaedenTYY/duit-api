package com.duit.anomaly

import com.duit.transaction.Transaction
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID

@Service
class AnomalyDetectionService(
    private val modelRepository: AnomalyModelRepository,
    private val alertRepository: AnomalyAlertRepository,
    private val historyRepository: AnomalyTransactionHistoryRepository,
    private val featureExtractor: TransactionFeatureExtractor,
    private val scorer: HstInspiredAnomalyScorer,
    private val modelUpdater: OnlineAnomalyModelUpdater
) {
    @Transactional
    fun processTransaction(transaction: Transaction): Mono<AnomalyProcessingResult> {
        val transactionId = transaction.id
            ?: return Mono.error(IllegalArgumentException("Transaction must be persisted before anomaly scoring"))

        return modelRepository.initializeAndLock(transaction.userId)
            .flatMap { storedModel ->
                val baseline = if (storedModel.observationCount == 0L) {
                    historyRepository.findBootstrapHistory(transaction.userId, transactionId)
                        .reduce(storedModel) { model, historicalTransaction ->
                            modelUpdater.update(model, historicalTransaction)
                        }
                } else {
                    Mono.just(storedModel)
                }
                baseline.flatMap { model ->
                    alertRepository.transactionContext(transaction.merchantId, transaction.categoryId)
                        .flatMap { context ->
                            val features = featureExtractor.extract(transaction, context, model)
                            val scoring = scorer.score(features, model)
                            val updatedModel = modelUpdater.update(model, transaction)

                            modelRepository.save(transaction.userId, updatedModel)
                                .then(
                                    if (scoring.isAnomaly) {
                                        alertRepository.save(transaction.userId, transactionId, scoring)
                                            .map { alert -> AnomalyProcessingResult(scoring, alert) }
                                    } else {
                                        Mono.just(AnomalyProcessingResult(scoring, null))
                                    }
                                )
                        }
                }
        }
    }

    fun list(userId: UUID): Flux<AnomalyAlertResponse> =
        alertRepository.findByUserId(userId).map { it.toResponse() }

    fun latest(userId: UUID): Mono<AnomalyAlertResponse> =
        alertRepository.findLatestByUserId(userId)
            .switchIfEmpty(Mono.error(AnomalyNotFoundException("No anomaly alerts found")))
            .map { it.toResponse() }

    @Transactional
    fun resolve(userId: UUID, alertId: UUID, request: ResolveAnomalyRequest): Mono<AnomalyAlertResponse> {
        val status = request.status
        if (status == null || status == AnomalyStatus.pending) {
            return Mono.error(InvalidAnomalyResolutionException("Status must be confirmed or dismissed"))
        }

        return alertRepository.findByIdAndUserId(alertId, userId)
            .switchIfEmpty(Mono.error(AnomalyNotFoundException("Anomaly alert not found")))
            .flatMap { existing ->
                if (existing.status != AnomalyStatus.pending) {
                    Mono.just(existing)
                } else {
                    alertRepository.resolve(alertId, userId, status)
                        .flatMap { resolved ->
                            if (status != AnomalyStatus.dismissed) {
                                Mono.just(resolved)
                            } else {
                                modelRepository.initializeAndLock(userId)
                                    .flatMap { model ->
                                        modelRepository.save(
                                            userId,
                                            modelUpdater.recordDismissal(
                                                model,
                                                resolved.features.feedbackSignature
                                            )
                                        )
                                    }
                                    .thenReturn(resolved)
                            }
                        }
                }
            }
            .map { it.toResponse() }
    }
}

class AnomalyNotFoundException(message: String) : RuntimeException(message)
class InvalidAnomalyResolutionException(message: String) : RuntimeException(message)
