package com.duit.anomaly

import com.fasterxml.jackson.databind.ObjectMapper
import com.duit.transaction.Transaction
import io.r2dbc.spi.Row
import io.r2dbc.spi.RowMetadata
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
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
                        objectMapper.readValue(
                            requireNotNull(row.get("state", String::class.java)),
                            OnlineAnomalyModel::class.java
                        )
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
}

@Repository
class AnomalyAlertRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {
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
        result: AnomalyScoringResult
    ): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            INSERT INTO anomaly_alerts (
                user_id, transaction_id, anomaly_score, threshold, features, title, explanation
            )
            VALUES (
                :userId, :transactionId, :score, :threshold, CAST(:features AS JSONB), :title, :explanation
            )
            ON CONFLICT (transaction_id) DO NOTHING
            RETURNING id, user_id, transaction_id, anomaly_score, threshold,
                      features::text AS features, title, explanation, status, created_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("transactionId", transactionId)
            .bind("score", result.score)
            .bind("threshold", result.threshold)
            .bind("features", objectMapper.writeValueAsString(result.features))
            .bind("title", result.title)
            .bind("explanation", result.explanation)
            .map(::mapAlert)
            .one()
            .switchIfEmpty(findByTransactionId(transactionId))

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

    fun resolve(id: UUID, userId: UUID, status: AnomalyStatus): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            UPDATE anomaly_alerts
            SET status = :status
            WHERE id = :id AND user_id = :userId
            RETURNING id, user_id, transaction_id, anomaly_score, threshold,
                      features::text AS features, title, explanation, status, created_at
            """.trimIndent()
        )
            .bind("status", status.name)
            .bind("id", id)
            .bind("userId", userId)
            .map(::mapAlert)
            .one()

    private fun findByTransactionId(transactionId: UUID): Mono<AnomalyAlert> =
        databaseClient.sql(
            """
            SELECT id, user_id, transaction_id, anomaly_score, threshold,
                   features::text AS features, title, explanation, status, created_at
            FROM anomaly_alerts
            WHERE transaction_id = :transactionId
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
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
class AnomalyTransactionHistoryRepository(
    private val databaseClient: DatabaseClient
) {
    fun findBootstrapHistory(
        userId: UUID,
        currentTransactionId: UUID,
        limit: Int = 200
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
