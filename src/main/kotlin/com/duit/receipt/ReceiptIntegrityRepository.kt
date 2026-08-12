package com.duit.receipt

import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

@Repository
class ReceiptIntegrityRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun findOtherTerminalByImageForUpdate(
        userId: UUID,
        imageHash: String,
        extractionId: UUID
    ): UUID? = databaseClient.sql(
        """
        SELECT id
        FROM receipt_extractions
        WHERE user_id = :userId
          AND image_hash = :imageHash
          AND id <> :extractionId
          AND status IN ('confirmed', 'transaction_deleted')
        FOR UPDATE
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("imageHash", imageHash)
        .bind("extractionId", extractionId)
        .map { row, _ -> requireNotNull(row.get("id", UUID::class.java)) }
        .first()
        .awaitSingleOrNull()

    suspend fun markConfirmed(
        extractionId: UUID,
        userId: UUID,
        transactionId: UUID,
        transactionOccurredAt: Instant
    ) {
        val updated = databaseClient.sql(
            """
            UPDATE receipt_extractions
            SET status = 'confirmed',
                transaction_id = :transactionId,
                transaction_occurred_at = :transactionOccurredAt
            WHERE id = :extractionId AND user_id = :userId AND status = 'pending'
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("extractionId", extractionId)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        if (updated != 1L) throw ReceiptConflictException()
    }

    suspend fun linkItems(extractionId: UUID, transactionId: UUID, transactionOccurredAt: Instant) {
        databaseClient.sql(
            """
            UPDATE receipt_items
            SET transaction_id = :transactionId,
                transaction_occurred_at = :transactionOccurredAt
            WHERE receipt_extraction_id = :extractionId
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("extractionId", extractionId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
    }
}

class ReceiptConflictException : RuntimeException("Receipt source is already terminal")

