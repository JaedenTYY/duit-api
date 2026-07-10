package com.duit.anomaly

import com.duit.transaction.Transaction
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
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
    suspend fun processTransaction(transaction: Transaction): AnomalyProcessingResult {
        val transactionId = transaction.id
            ?: throw IllegalArgumentException("Transaction must be persisted before anomaly scoring")

        val storedModel = modelRepository.initializeAndLock(transaction.userId).awaitSingle()
        val model = if (storedModel.observationCount == 0L) {
            historyRepository.findBootstrapHistory(transaction.userId, transactionId)
                .reduce(storedModel) { currentModel, historicalTransaction ->
                    modelUpdater.update(currentModel, historicalTransaction)
                }
                .awaitSingle()
        } else {
            storedModel
        }

        val context = alertRepository.transactionContext(transaction.merchantId, transaction.categoryId).awaitSingle()
        val features = featureExtractor.extract(transaction, context, model)
        val scoring = scorer.score(features, model)
        val updatedModel = modelUpdater.update(model, transaction)

        modelRepository.save(transaction.userId, updatedModel).awaitSingleOrNull()

        return if (scoring.isAnomaly) {
            val alert = alertRepository.save(transaction.userId, transactionId, scoring).awaitSingle()
            AnomalyProcessingResult(scoring, alert)
        } else {
            AnomalyProcessingResult(scoring, null)
        }
    }

    suspend fun list(userId: UUID): List<AnomalyAlertResponse> =
        alertRepository.findByUserId(userId).map { it.toResponse() }.collectList().awaitSingle()

    suspend fun latest(userId: UUID): AnomalyAlertResponse {
        val latest = alertRepository.findLatestByUserId(userId).awaitSingleOrNull()
            ?: throw AnomalyNotFoundException("No anomaly alerts found")
        return latest.toResponse()
    }

    @Transactional
    suspend fun resolve(userId: UUID, alertId: UUID, request: ResolveAnomalyRequest): AnomalyAlertResponse {
        val status = request.status
        if (status == null || status == AnomalyStatus.pending) {
            throw InvalidAnomalyResolutionException("Status must be confirmed or dismissed")
        }

        val existing = alertRepository.findByIdAndUserId(alertId, userId).awaitSingleOrNull()
            ?: throw AnomalyNotFoundException("Anomaly alert not found")

        if (existing.status != AnomalyStatus.pending) {
            return existing.toResponse()
        }

        val resolved = alertRepository.resolve(alertId, userId, status).awaitSingle()
        if (status == AnomalyStatus.dismissed) {
            val model = modelRepository.initializeAndLock(userId).awaitSingle()
            val updatedModel = modelUpdater.recordDismissal(model, resolved.features.feedbackSignature)
            modelRepository.save(userId, updatedModel).awaitSingleOrNull()
        }
        return resolved.toResponse()
    }
}

class AnomalyNotFoundException(message: String) : RuntimeException(message)
class InvalidAnomalyResolutionException(message: String) : RuntimeException(message)
