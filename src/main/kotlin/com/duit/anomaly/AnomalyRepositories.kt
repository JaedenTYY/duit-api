package com.duit.anomaly

import com.fasterxml.jackson.databind.ObjectMapper
import com.duit.transaction.Transaction
import io.r2dbc.spi.Row
import io.r2dbc.spi.RowMetadata
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Repository
class AnomalyModelRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {
    fun initializeAndLock(userId: UUID): Mono<OnlineAnomalyModel> {
        val initialState = objectMapper.writeValueAsString(OnlineAnomalyModel())
        return databaseClient.sql(
            """
            INSERT INTO anomaly_models (user_id, state)
            VALUES (:userId, CAST(:state AS JSONB))
            ON CONFLICT (user_id) DO NOTHING
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("state", initialState)
            .fetch()
            .rowsUpdated()
            .then(
                databaseClient.sql(
                    """
                    SELECT state::text AS state
                    FROM anomaly_models
                    WHERE user_id = :userId
                    FOR UPDATE
                    """.trimIndent()
                )
                    .bind("userId", userId)
                    .map { row, _ ->
                        deserializeState(requireNotNull(row.get("state", String::class.java)))
                    }
                    .one()
            )
    }

    fun save(userId: UUID, model: OnlineAnomalyModel): Mono<Void> =
        databaseClient.sql(
            """
            UPDATE anomaly_models
            SET state = CAST(:state AS JSONB), updated_at = NOW()
            WHERE user_id = :userId
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("state", objectMapper.writeValueAsString(model))
            .fetch()
            .rowsUpdated()
            .then()

    internal fun deserializeState(state: String): OnlineAnomalyModel =
        try {
            objectMapper.readValue(state, OnlineAnomalyModel::class.java)
        } catch (exception: Exception) {
            logger.warn(
                "Stored anomaly model could not be deserialized and will be rebuilt from history",
                exception
            )
            OnlineAnomalyModel()
        }

    companion object {
        private val logger = LoggerFactory.getLogger(AnomalyModelRepository::class.java)
    }
}

@Repository
class AnomalyAlertRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {
    fun isTransfer(categoryId: UUID?): Mono<Boolean> =
        if (categoryId == null) Mono.just(false)
        else databaseClient.sql("SELECT EXISTS (SELECT 1 FROM categories WHERE id = :categoryId AND name = 'Transfer' AND is_system) AS transfer")
            .bind("categoryId", categoryId)
            .map { row, _ -> row.get("transfer", java.lang.Boolean::class.java) == true }
            .one()

    fun transactionContext(merchantId: UUID?, categoryId: UUID?): Mono<TransactionContext> {
        var spec = databaseClient.sql(
            """
            SELECT COALESCE((SELECT name FROM merchants WHERE id = :merchantId), 'Unknown merchant') AS merchant_name,
                   COALESCE((SELECT name FROM categories WHERE id = :categoryId), 'Other') AS category_name
            """.trimIndent()
        )
        spec = if (merchantId == null) {
            spec.bindNull("merchantId", UUID::class.java)
        } else {
            spec.bind("merchantId", merchantId)
        }
        spec = if (categoryId == null) {
            spec.bindNull("categoryId", UUID::class.java)
        } else {
            spec.bind("categoryId", categoryId)
        }
        return spec.map { row, _ ->
            TransactionContext(
                merchantName = row.get("merchant_name", String::class.java) ?: "Unknown merchant",
                categoryName = row.get("category_name", String::class.java) ?: "Other"
            )
        }.one()
    }

    fun save(
        userId: UUID,
        transactionId: UUID,
        transactionOccurredAt: Instant,
        result: AnomalyScoringResult
    ): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            INSERT INTO anomaly_alerts (
                user_id, transaction_id, transaction_occurred_at,
                anomaly_score, threshold, features, title, explanation
            )
            VALUES (
                :userId, :transactionId, :transactionOccurredAt,
                :score, :threshold, CAST(:features AS JSONB), :title, :explanation
            )
            ON CONFLICT (transaction_id) DO NOTHING
            RETURNING id, user_id, transaction_id, anomaly_score, threshold,
                      features::text AS features, title, explanation, status, created_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("score", result.score)
            .bind("threshold", result.threshold)
            .bind("features", objectMapper.writeValueAsString(result.features))
            .bind("title", result.title)
            .bind("explanation", result.explanation)
            .map(::mapAlert)
            .one()
            .switchIfEmpty(findByTransactionIdAndUserId(transactionId, userId))

    fun findByUserId(userId: UUID): Flux<AnomalyAlert> =
        databaseClient.sql(
            """
            SELECT id, user_id, transaction_id, anomaly_score, threshold,
                   features::text AS features, title, explanation, status, created_at
            FROM anomaly_alerts
            WHERE user_id = :userId
            ORDER BY created_at DESC
            LIMIT 100
            """.trimIndent()
        )
            .bind("userId", userId)
            .map(::mapAlert)
            .all()

    fun findLatestByUserId(userId: UUID): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            SELECT id, user_id, transaction_id, anomaly_score, threshold,
                   features::text AS features, title, explanation, status, created_at
            FROM anomaly_alerts
            WHERE user_id = :userId
            ORDER BY created_at DESC
            LIMIT 1
            """.trimIndent()
        )
            .bind("userId", userId)
            .map(::mapAlert)
            .one()

    fun findByIdAndUserId(id: UUID, userId: UUID): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            SELECT id, user_id, transaction_id, anomaly_score, threshold,
                   features::text AS features, title, explanation, status, created_at
            FROM anomaly_alerts
            WHERE id = :id AND user_id = :userId
            """.trimIndent()
        )
            .bind("id", id)
            .bind("userId", userId)
            .map(::mapAlert)
            .one()

    fun resolvePending(id: UUID, userId: UUID, status: AnomalyStatus): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            UPDATE anomaly_alerts
            SET status = :status
            WHERE id = :id AND user_id = :userId AND status = 'pending'
            RETURNING id, user_id, transaction_id, anomaly_score, threshold,
                      features::text AS features, title, explanation, status, created_at
            """.trimIndent()
        )
            .bind("status", status.name)
            .bind("id", id)
            .bind("userId", userId)
            .map(::mapAlert)
            .one()

    private fun findByTransactionIdAndUserId(
        transactionId: UUID,
        userId: UUID
    ): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            SELECT id, user_id, transaction_id, anomaly_score, threshold,
                   features::text AS features, title, explanation, status, created_at
            FROM anomaly_alerts
            WHERE transaction_id = :transactionId AND user_id = :userId
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("userId", userId)
            .map(::mapAlert)
            .one()

    private fun mapAlert(row: Row, metadata: RowMetadata): AnomalyAlert {
        @Suppress("UNUSED_VARIABLE")
        val ignored = metadata
        return AnomalyAlert(
            id = requireNotNull(row.get("id", UUID::class.java)),
            userId = requireNotNull(row.get("user_id", UUID::class.java)),
            transactionId = requireNotNull(row.get("transaction_id", UUID::class.java)),
            anomalyScore = requireNotNull(row.get("anomaly_score", BigDecimal::class.java)),
            threshold = requireNotNull(row.get("threshold", BigDecimal::class.java)),
            features = objectMapper.readValue(
                requireNotNull(row.get("features", String::class.java)),
                AnomalyFeatureVector::class.java
            ),
            title = requireNotNull(row.get("title", String::class.java)),
            explanation = requireNotNull(row.get("explanation", String::class.java)),
            status = AnomalyStatus.valueOf(requireNotNull(row.get("status", String::class.java))),
            createdAt = requireNotNull(row.get("created_at", Instant::class.java))
        )
    }
}

@Repository
class AnomalyProcessingResultRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {
    fun findByTransactionIdAndUserId(
        transactionId: UUID,
        userId: UUID
    ): Mono<StoredAnomalyProcessingResult> =
        databaseClient.sql(
            """
            SELECT transaction_id, transaction_occurred_at, user_id,
                   algorithm, model_version, anomaly_score,
                   threshold, raw_hst_mass_depth_score, cold_start, is_anomaly,
                   features::text AS features, title, explanation, alert_id, processed_at
            FROM anomaly_transaction_scores
            WHERE transaction_id = :transactionId AND user_id = :userId
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("userId", userId)
            .map(::mapResult)
            .one()

    fun save(
        transactionId: UUID,
        transactionOccurredAt: Instant,
        userId: UUID,
        scoring: AnomalyScoringResult,
        alertId: UUID?
    ): Mono<Void> {
        var spec = databaseClient.sql(
            """
            INSERT INTO anomaly_transaction_scores (
                transaction_id, transaction_occurred_at, user_id,
                algorithm, model_version, anomaly_score,
                threshold, raw_hst_mass_depth_score, cold_start, is_anomaly,
                features, title, explanation, alert_id
            )
            VALUES (
                :transactionId, :transactionOccurredAt, :userId,
                :algorithm, :modelVersion, :score,
                :threshold, :rawScore, :coldStart, :isAnomaly,
                CAST(:features AS JSONB), :title, :explanation, :alertId
            )
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("userId", userId)
            .bind("algorithm", HstAnomalyScorer.ALGORITHM)
            .bind("modelVersion", HstAnomalyScorer.MODEL_VERSION)
            .bind("score", scoring.score)
            .bind("threshold", scoring.threshold)
            .bind("coldStart", scoring.coldStart)
            .bind("isAnomaly", scoring.isAnomaly)
            .bind("features", objectMapper.writeValueAsString(scoring.features))
            .bind("title", scoring.title)
            .bind("explanation", scoring.explanation)
        spec = scoring.rawHstMassDepthScore?.let { spec.bind("rawScore", it) }
            ?: spec.bindNull("rawScore", java.lang.Double::class.java)
        spec = alertId?.let { spec.bind("alertId", it) }
            ?: spec.bindNull("alertId", UUID::class.java)
        return spec.fetch()
            .rowsUpdated()
            .flatMap { rows ->
                if (rows == 1L) {
                    Mono.empty()
                } else {
                    Mono.error(
                        IllegalStateException(
                            "Expected one anomaly processing result row, updated $rows"
                        )
                    )
                }
            }
    }

    private fun mapResult(row: Row, metadata: RowMetadata): StoredAnomalyProcessingResult {
        @Suppress("UNUSED_VARIABLE")
        val ignored = metadata
        return StoredAnomalyProcessingResult(
            transactionId = requireNotNull(row.get("transaction_id", UUID::class.java)),
            transactionOccurredAt =
                requireNotNull(row.get("transaction_occurred_at", Instant::class.java)),
            userId = requireNotNull(row.get("user_id", UUID::class.java)),
            scoring = AnomalyScoringResult(
                score = requireNotNull(row.get("anomaly_score", BigDecimal::class.java)),
                threshold = requireNotNull(row.get("threshold", BigDecimal::class.java)),
                rawHstMassDepthScore =
                    row.get("raw_hst_mass_depth_score", java.lang.Double::class.java)?.toDouble(),
                title = requireNotNull(row.get("title", String::class.java)),
                explanation = requireNotNull(row.get("explanation", String::class.java)),
                features = objectMapper.readValue(
                    requireNotNull(row.get("features", String::class.java)),
                    AnomalyFeatureVector::class.java
                ),
                isAnomaly =
                    requireNotNull(row.get("is_anomaly", java.lang.Boolean::class.java)).booleanValue(),
                coldStart =
                    requireNotNull(row.get("cold_start", java.lang.Boolean::class.java)).booleanValue()
            ),
            alertId = row.get("alert_id", UUID::class.java),
            processedAt = requireNotNull(row.get("processed_at", Instant::class.java))
        )
    }
}

@Repository
class AnomalyTransactionHistoryRepository(
    private val databaseClient: DatabaseClient
) {
    fun findBootstrapHistory(
        userId: UUID,
        currentTransactionId: UUID,
        limit: Int
    ): Flux<Transaction> =
        databaseClient.sql(
            """
            SELECT *
            FROM (
                SELECT id, user_id, amount, currency, amount_myr, fx_rate, merchant_id,
                       category_id, source, occurred_at, created_at
                FROM transactions
                WHERE user_id = :userId
                  AND id <> :currentTransactionId
                ORDER BY occurred_at DESC, id DESC
                LIMIT :limit
            ) history
            ORDER BY occurred_at ASC, id ASC
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("currentTransactionId", currentTransactionId)
            .bind("limit", limit)
            .map { row, _ ->
                Transaction(
                    id = requireNotNull(row.get("id", UUID::class.java)),
                    userId = requireNotNull(row.get("user_id", UUID::class.java)),
                    amount = requireNotNull(row.get("amount", BigDecimal::class.java)),
                    currency = requireNotNull(row.get("currency", String::class.java)),
                    amountMyr = requireNotNull(row.get("amount_myr", BigDecimal::class.java)),
                    fxRate = requireNotNull(row.get("fx_rate", BigDecimal::class.java)),
                    merchantId = row.get("merchant_id", UUID::class.java),
                    categoryId = row.get("category_id", UUID::class.java),
                    description = null,
                    source = requireNotNull(row.get("source", String::class.java)),
                    occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java)),
                    createdAt = requireNotNull(row.get("created_at", Instant::class.java))
                )
            }
            .all()
}
