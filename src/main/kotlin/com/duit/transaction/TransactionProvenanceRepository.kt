package com.duit.transaction

import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

@Repository
class TransactionProvenanceRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun transitionToDeleted(transaction: Transaction) {
        val transactionId = requireNotNull(transaction.id)
        tombstoneGmail(transactionId, transaction.occurredAt, transaction.userId)
        markSourceDeleted(
            table = "receipt_extractions",
            liveStatus = "confirmed",
            transactionId = transactionId,
            occurredAt = transaction.occurredAt,
            userId = transaction.userId
        )
        markStatementDeleted(transactionId, transaction.occurredAt, transaction.userId)
        markSourceDeleted(
            table = "email_extractions",
            liveStatus = "confirmed",
            transactionId = transactionId,
            occurredAt = transaction.occurredAt,
            userId = transaction.userId
        )
    }

    private suspend fun tombstoneGmail(transactionId: UUID, occurredAt: Instant, userId: UUID) {
        databaseClient.sql(
            """
            INSERT INTO gmail_source_tombstones (user_id, gmail_message_id, reason)
            SELECT user_id, gmail_message_id, 'transaction_deleted'
            FROM email_extractions
            WHERE transaction_id = :transactionId
              AND transaction_occurred_at = :occurredAt
              AND user_id = :userId
            ON CONFLICT (user_id, gmail_message_id)
            DO UPDATE SET reason = 'transaction_deleted', created_at = NOW()
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("occurredAt", occurredAt)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
    }

    private suspend fun markStatementDeleted(transactionId: UUID, occurredAt: Instant, userId: UUID) {
        databaseClient.sql(
            """
            UPDATE statement_rows
            SET status = 'transaction_deleted',
                transaction_id = NULL,
                transaction_occurred_at = NULL
            WHERE transaction_id = :transactionId
              AND transaction_occurred_at = :occurredAt
              AND user_id = :userId
              AND status = 'imported'
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("occurredAt", occurredAt)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
    }

    private suspend fun markSourceDeleted(
        table: String,
        liveStatus: String,
        transactionId: UUID,
        occurredAt: Instant,
        userId: UUID
    ) {
        require(table in SOURCE_TABLES)
        databaseClient.sql(
            """
            UPDATE $table
            SET status = 'transaction_deleted',
                transaction_id = NULL,
                transaction_occurred_at = NULL
            WHERE transaction_id = :transactionId
              AND transaction_occurred_at = :occurredAt
              AND user_id = :userId
              AND status = :liveStatus
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("occurredAt", occurredAt)
            .bind("userId", userId)
            .bind("liveStatus", liveStatus)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
    }

    companion object {
        private val SOURCE_TABLES = setOf("receipt_extractions", "email_extractions")
    }
}
