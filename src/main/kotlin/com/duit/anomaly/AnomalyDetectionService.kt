package com.duit.anomaly

import com.duit.transaction.Transaction
import com.duit.transaction.TransactionPostWriteProcessor
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

@Service
class AnomalyDetectionService(
    private val modelRepository: AnomalyModelRepository,
    private val alertRepository: AnomalyAlertRepository,
    private val processingResultRepository: AnomalyProcessingResultRepository,
    private val historyRepository: AnomalyTransactionHistoryRepository,
    private val featureExtractor: TransactionFeatureExtractor,
    private val featureProjector: HstFeatureProjector,
    private val scorer: HstAnomalyScorer,
    private val modelUpdater: OnlineAnomalyModelUpdater,
    private val properties: AnomalyProperties
) {
    @Transactional
    suspend fun processTransaction(transaction: Transaction): AnomalyProcessingResult {
        val transactionId = transaction.id
            ?: throw IllegalArgumentException("Transaction must be persisted before anomaly scoring")

        val storedModel = modelRepository.initializeAndLock(transaction.userId).awaitSingle()
        val alreadyProcessed = processingResultRepository.findByTransactionIdAndUserId(
            transactionId,
            transaction.userId
        ).awaitSingleOrNull()
        if (alreadyProcessed != null) {
            val existingAlert = alreadyProcessed.alertId?.let { alertId ->
                alertRepository.findByIdAndUserId(alertId, transaction.userId).awaitSingle()
            }
            return AnomalyProcessingResult(alreadyProcessed.scoring, existingAlert)
        }

        val model = rebuildIfRequired(storedModel, transaction.userId, transactionId)

        val context = alertRepository.transactionContext(transaction.merchantId, transaction.categoryId).awaitSingle()
        val features = featureExtractor.extract(transaction, context, model)
        val modelFeatures = featureProjector.project(transaction, features)
        val scoringOutcome = scorer.observe(modelFeatures, features, requireNotNull(model.hst))
        val updatedModel = modelUpdater.update(
            model.copy(hst = scoringOutcome.state),
            transaction
        )

        modelRepository.save(transaction.userId, updatedModel).awaitSingleOrNull()

        val scoring = applyDismissalFeedback(scoringOutcome.scoring, model)
        val alert = if (scoring.isAnomaly) {
            alertRepository.save(
                transaction.userId,
                transactionId,
                transaction.occurredAt,
                scoring
            ).awaitSingle()
        } else {
            null
        }
        processingResultRepository.save(
            transactionId = transactionId,
            transactionOccurredAt = transaction.occurredAt,
            userId = transaction.userId,
            scoring = scoring,
            alertId = alert?.id
        ).awaitSingleOrNull()
        return AnomalyProcessingResult(scoring, alert)
    }

    private suspend fun rebuildIfRequired(
        storedModel: OnlineAnomalyModel,
        userId: UUID,
        currentTransactionId: UUID
    ): OnlineAnomalyModel {
        if (scorer.isCompatible(storedModel)) return storedModel

        var rebuilt = OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = scorer.initialState(),
            dismissedSignatures = storedModel.dismissedSignatures
        )
        val history = historyRepository.findBootstrapHistory(
            userId,
            currentTransactionId,
            properties.hst.bootstrapLimit
        ).collectList().awaitSingle()

        history.forEach { historicalTransaction ->
            val explanationFeatures = featureExtractor.extract(
                historicalTransaction,
                TransactionContext("Historical merchant", "Historical category"),
                rebuilt
            )
            val modelFeatures = featureProjector.project(historicalTransaction, explanationFeatures)
            val outcome = scorer.observe(
                modelFeatures,
                explanationFeatures,
                requireNotNull(rebuilt.hst)
            )
            rebuilt = modelUpdater.update(
                rebuilt.copy(hst = outcome.state),
                historicalTransaction
            )
        }
        return rebuilt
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
            if (existing.status == status) return existing.toResponse()
            throw AnomalyConflictException()
        }

        val resolved = alertRepository.resolvePending(alertId, userId, status).awaitSingleOrNull()
        if (resolved == null) {
            val winner = alertRepository.findByIdAndUserId(alertId, userId).awaitSingleOrNull()
                ?: throw AnomalyNotFoundException("Anomaly alert not found")
            if (winner.status == status) return winner.toResponse()
            throw AnomalyConflictException()
        }
        if (status == AnomalyStatus.dismissed) {
            val model = modelRepository.initializeAndLock(userId).awaitSingle()
            val updatedModel = modelUpdater.recordDismissal(model, resolved.features.feedbackSignature)
            modelRepository.save(userId, updatedModel).awaitSingleOrNull()
        }
        return resolved.toResponse()
    }
}

internal fun applyDismissalFeedback(
    scoring: AnomalyScoringResult,
    model: OnlineAnomalyModel
): AnomalyScoringResult {
    val features = scoring.features
    val contextualReasons = setOf(
        TransactionFeatureExtractor.MERCHANT_REASON,
        TransactionFeatureExtractor.CATEGORY_REASON,
        TransactionFeatureExtractor.TIME_REASON
    )
    // Dismissals can silence familiar contextual alerts, while strong or financial signals retain their score decision.
    val repeatedDismissals = model.dismissedSignatures.getOrDefault(features.feedbackSignature, 0) >= 2
    val isKnownContext = features.merchantId != null && features.categoryId != null &&
        features.reasonCodes.isNotEmpty() && features.reasonCodes.all { it in contextualReasons }
    return if (scoring.isAnomaly && scoring.score < BigDecimal.ONE &&
        repeatedDismissals && isKnownContext
    ) scoring.copy(isAnomaly = false) else scoring
}

@Service
class AnomalyTransactionPostWriteProcessor(
    private val anomalyDetectionService: AnomalyDetectionService,
    private val alertRepository: AnomalyAlertRepository
) : TransactionPostWriteProcessor {
    override suspend fun process(transaction: Transaction) {
        // Money moved between your own accounts is not spending: it is neither scored nor learned from.
        if (alertRepository.isTransfer(transaction.categoryId).awaitSingle()) return
        anomalyDetectionService.processTransaction(transaction)
    }
}

class AnomalyNotFoundException(message: String) : RuntimeException(message)
class InvalidAnomalyResolutionException(message: String) : RuntimeException(message)
class AnomalyConflictException : RuntimeException("Anomaly alert was resolved differently")
