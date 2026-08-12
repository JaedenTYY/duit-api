package com.duit.integrity

import io.r2dbc.spi.Row
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

data class FinancialIdempotencyRecord(
    val requestHash: String,
    val state: String,
    val responseSchemaVersion: Short?,
    val responseStatus: Short?,
    val responseData: String?,
    val expiresAt: Instant
)

@Repository
class FinancialIdempotencyRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun currentLockTimeout(): String = databaseClient.sql(
        "SELECT current_setting('lock_timeout') AS lock_timeout"
    )
        .map { row, _ -> requireNotNull(row.get("lock_timeout", String::class.java)) }
        .one()
        .awaitSingle()

    suspend fun configureBoundedWait(timeout: String) {
        databaseClient.sql("SELECT set_config('lock_timeout', :timeout, true)")
            .bind("timeout", timeout)
            .map { row, _ -> requireNotNull(row.get(0, String::class.java)) }
            .one()
            .awaitSingle()
    }

    suspend fun restoreLockTimeout(timeout: String) {
        databaseClient.sql("SELECT set_config('lock_timeout', :timeout, true)")
            .bind("timeout", timeout)
            .map { row, _ -> requireNotNull(row.get(0, String::class.java)) }
            .one()
            .awaitSingle()
    }

    suspend fun claimOrReclaimWithBoundedWait(
        timeout: String,
        userId: UUID,
        operation: String,
        keyHash: String,
        requestHash: String,
        expiresAt: Instant
    ): FinancialIdempotencyRecord? {
        val previousLockTimeout = currentLockTimeout()
        configureBoundedWait(timeout)
        val claim = claimOrReclaim(
            userId = userId,
            operation = operation,
            keyHash = keyHash,
            requestHash = requestHash,
            expiresAt = expiresAt
        )
        restoreLockTimeout(previousLockTimeout)
        return claim
    }

    suspend fun claimOrReclaim(
        userId: UUID,
        operation: String,
        keyHash: String,
        requestHash: String,
        expiresAt: Instant
    ): FinancialIdempotencyRecord? = databaseClient.sql(
        """
        INSERT INTO financial_idempotency_records (
            user_id, operation, key_hash, request_hash, state, expires_at
        ) VALUES (
            :userId, :operation, :keyHash, :requestHash, 'in_progress', :expiresAt
        )
        ON CONFLICT (user_id, operation, key_hash)
        DO UPDATE SET
            request_hash = EXCLUDED.request_hash,
            state = 'in_progress',
            response_schema_version = NULL,
            response_status = NULL,
            response_data = NULL,
            created_at = NOW(),
            completed_at = NULL,
            expires_at = EXCLUDED.expires_at
        WHERE financial_idempotency_records.expires_at <= NOW()
        RETURNING request_hash, state, response_schema_version, response_status,
                  response_data::text AS response_data, expires_at
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("operation", operation)
        .bind("keyHash", keyHash)
        .bind("requestHash", requestHash)
        .bind("expiresAt", expiresAt)
        .map(::mapRecord)
        .one()
        .awaitSingleOrNull()

    suspend fun find(
        userId: UUID,
        operation: String,
        keyHash: String
    ): FinancialIdempotencyRecord? = databaseClient.sql(
        """
        SELECT request_hash, state, response_schema_version, response_status,
               response_data::text AS response_data, expires_at
        FROM financial_idempotency_records
        WHERE user_id = :userId AND operation = :operation AND key_hash = :keyHash
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("operation", operation)
        .bind("keyHash", keyHash)
        .map(::mapRecord)
        .one()
        .awaitSingleOrNull()

    suspend fun complete(
        userId: UUID,
        operation: String,
        keyHash: String,
        requestHash: String,
        responseStatus: Short,
        responseData: String
    ) {
        val updated = databaseClient.sql(
            """
            UPDATE financial_idempotency_records
            SET state = 'completed',
                response_schema_version = 1,
                response_status = :responseStatus,
                response_data = CAST(:responseData AS JSONB),
                completed_at = NOW()
            WHERE user_id = :userId
              AND operation = :operation
              AND key_hash = :keyHash
              AND request_hash = :requestHash
              AND state = 'in_progress'
            """.trimIndent()
        )
            .bind("responseStatus", responseStatus)
            .bind("responseData", responseData)
            .bind("userId", userId)
            .bind("operation", operation)
            .bind("keyHash", keyHash)
            .bind("requestHash", requestHash)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        check(updated == 1L) { "Idempotency completion lost ownership" }
    }

    fun cleanupExpired(batchSize: Int) = databaseClient.sql(
        """
        DELETE FROM financial_idempotency_records
        WHERE ctid IN (
            SELECT ctid
            FROM financial_idempotency_records
            WHERE expires_at <= NOW()
            ORDER BY expires_at
            LIMIT :batchSize
        )
        """.trimIndent()
    )
        .bind("batchSize", batchSize)
        .fetch()
        .rowsUpdated()

    private fun mapRecord(row: Row, @Suppress("UNUSED_PARAMETER") metadata: io.r2dbc.spi.RowMetadata) =
        FinancialIdempotencyRecord(
            requestHash = requireNotNull(row.get("request_hash", String::class.java)),
            state = requireNotNull(row.get("state", String::class.java)),
            responseSchemaVersion = row.get("response_schema_version", java.lang.Short::class.java)?.toShort(),
            responseStatus = row.get("response_status", java.lang.Short::class.java)?.toShort(),
            responseData = row.get("response_data", String::class.java),
            expiresAt = requireNotNull(row.get("expires_at", Instant::class.java))
        )
}
