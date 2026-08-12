package com.duit.statement

import io.r2dbc.spi.Row
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Repository
class StatementRepository(
    private val databaseClient: DatabaseClient
) {
    fun findUploadByHash(userId: UUID, fileHash: String): Mono<StatementUpload> =
        databaseClient.sql(
            """
            SELECT id, user_id, file_name, file_hash, status, created_at, confirmed_at
            FROM statement_uploads
            WHERE user_id = :userId AND file_hash = :fileHash
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("fileHash", fileHash)
            .map { row, _ -> mapUpload(row) }
            .one()

    fun findUpload(userId: UUID, uploadId: UUID): Mono<StatementUpload> =
        databaseClient.sql(
            """
            SELECT id, user_id, file_name, file_hash, status, created_at, confirmed_at
            FROM statement_uploads
            WHERE id = :uploadId AND user_id = :userId
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .bind("userId", userId)
            .map { row, _ -> mapUpload(row) }
            .one()

    fun findUploadForUpdate(userId: UUID, uploadId: UUID): Mono<StatementUpload> =
        databaseClient.sql(
            """
            SELECT id, user_id, file_name, file_hash, status, created_at, confirmed_at
            FROM statement_uploads
            WHERE id = :uploadId AND user_id = :userId
            FOR UPDATE
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .bind("userId", userId)
            .map { row, _ -> mapUpload(row) }
            .one()

    fun insertUpload(userId: UUID, fileName: String, fileHash: String): Mono<StatementUpload> =
        databaseClient.sql(
            """
            INSERT INTO statement_uploads (user_id, file_name, file_hash)
            VALUES (:userId, :fileName, :fileHash)
            RETURNING id, user_id, file_name, file_hash, status, created_at, confirmed_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("fileName", fileName)
            .bind("fileHash", fileHash)
            .map { row, _ -> mapUpload(row) }
            .one()

    fun insertRow(uploadId: UUID, userId: UUID, row: CategorisedStatementDraft): Mono<Void> {
        var spec = databaseClient.sql(
            """
            INSERT INTO statement_rows (
                upload_id, user_id, source_row_index, row_hash, occurred_at, description, merchant_name, amount,
                currency, direction, suggested_category_id, categorisation_confidence
            )
            VALUES (
                :uploadId, :userId, :sourceRowIndex, :rowHash, :occurredAt, :description, :merchantName, :amount,
                :currency, :direction, :categoryId, :confidence
            )
            ON CONFLICT (upload_id, source_row_index) DO NOTHING
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .bind("userId", userId)
            .bind("sourceRowIndex", row.sourceRowIndex)
            .bind("rowHash", row.rowHash)
            .bind("occurredAt", row.draft.occurredAt)
            .bind("description", row.draft.description)
            .bind("merchantName", row.draft.merchantName)
            .bind("amount", row.draft.amount)
            .bind("currency", row.draft.currency)
            .bind("direction", row.draft.direction.name)
        spec = row.suggestedCategoryId?.let { spec.bind("categoryId", it) }
            ?: spec.bindNull("categoryId", UUID::class.java)
        spec = row.categorisationConfidence?.let { spec.bind("confidence", it) }
            ?: spec.bindNull("confidence", String::class.java)
        return spec.fetch().rowsUpdated().then()
    }

    fun findRows(uploadId: UUID, lock: Boolean = false): Flux<StatementRow> {
        val lockClause = if (lock) "FOR UPDATE OF sr" else ""
        return databaseClient.sql(
            """
            SELECT sr.id, sr.upload_id, sr.user_id, sr.source_row_index, sr.row_hash, sr.occurred_at, sr.description,
                   sr.merchant_name, sr.amount, sr.currency, sr.direction,
                   sr.suggested_category_id, c.name AS suggested_category_name,
                   sr.categorisation_confidence, sr.status, sr.transaction_id, sr.transaction_occurred_at
            FROM statement_rows sr
            LEFT JOIN categories c ON c.id = sr.suggested_category_id
            WHERE sr.upload_id = :uploadId
            ORDER BY sr.source_row_index ASC
            $lockClause
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .map { row, _ -> mapStatementRow(row) }
            .all()
    }

    fun markImported(
        rowId: UUID,
        userId: UUID,
        transactionId: UUID,
        transactionOccurredAt: Instant
    ): Mono<Void> =
        databaseClient.sql(
            """
            UPDATE statement_rows
            SET status = 'imported',
                transaction_id = :transactionId,
                transaction_occurred_at = :transactionOccurredAt
            WHERE id = :rowId AND user_id = :userId AND status = 'pending'
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("rowId", rowId)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .flatMap { updated ->
                if (updated == 1L) Mono.empty()
                else Mono.error(StatementConflictException("Statement row is no longer pending"))
            }

    fun markRemainingSkipped(uploadId: UUID): Mono<Long> =
        databaseClient.sql(
            """
            UPDATE statement_rows
            SET status = 'skipped'
            WHERE upload_id = :uploadId AND status = 'pending'
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .fetch()
            .rowsUpdated()

    fun confirmUpload(uploadId: UUID): Mono<Void> =
        databaseClient.sql(
            """
            UPDATE statement_uploads
            SET status = 'confirmed', confirmed_at = NOW()
            WHERE id = :uploadId AND status = 'pending'
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .fetch()
            .rowsUpdated()
            .then()

    fun deletePending(userId: UUID, uploadId: UUID): Mono<Long> =
        databaseClient.sql(
            """
            DELETE FROM statement_uploads
            WHERE id = :uploadId AND user_id = :userId AND status = 'pending'
            """.trimIndent()
        )
            .bind("uploadId", uploadId)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()

    private fun mapUpload(row: Row) = StatementUpload(
        id = requireNotNull(row.get("id", UUID::class.java)),
        userId = requireNotNull(row.get("user_id", UUID::class.java)),
        fileName = requireNotNull(row.get("file_name", String::class.java)),
        fileHash = requireNotNull(row.get("file_hash", String::class.java)),
        status = StatementUploadStatus.valueOf(requireNotNull(row.get("status", String::class.java))),
        createdAt = requireNotNull(row.get("created_at", Instant::class.java)),
        confirmedAt = row.get("confirmed_at", Instant::class.java)
    )

    private fun mapStatementRow(row: Row) = StatementRow(
        id = requireNotNull(row.get("id", UUID::class.java)),
        uploadId = requireNotNull(row.get("upload_id", UUID::class.java)),
        userId = requireNotNull(row.get("user_id", UUID::class.java)),
        sourceRowIndex = requireNotNull(row.get("source_row_index", Integer::class.java)).toInt(),
        rowHash = requireNotNull(row.get("row_hash", String::class.java)),
        occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java)),
        description = requireNotNull(row.get("description", String::class.java)),
        merchantName = requireNotNull(row.get("merchant_name", String::class.java)),
        amount = requireNotNull(row.get("amount", BigDecimal::class.java)),
        currency = requireNotNull(row.get("currency", String::class.java)),
        direction = StatementDirection.valueOf(requireNotNull(row.get("direction", String::class.java))),
        suggestedCategoryId = row.get("suggested_category_id", UUID::class.java),
        suggestedCategoryName = row.get("suggested_category_name", String::class.java),
        categorisationConfidence = row.get("categorisation_confidence", String::class.java),
        status = StatementRowStatus.valueOf(requireNotNull(row.get("status", String::class.java))),
        transactionId = row.get("transaction_id", UUID::class.java),
        transactionOccurredAt = row.get("transaction_occurred_at", Instant::class.java)
    )
}

@Service
class StatementPersistenceService(
    private val repository: StatementRepository
) {
    @Transactional
    fun saveDraft(
        userId: UUID,
        fileName: String,
        fileHash: String,
        rows: List<CategorisedStatementDraft>
    ): Mono<StatementUpload> =
        repository.findUploadByHash(userId, fileHash)
            .switchIfEmpty(
                repository.insertUpload(userId, fileName, fileHash)
                    .flatMap { upload ->
                        Flux.fromIterable(rows)
                            .concatMap { repository.insertRow(upload.id, userId, it) }
                            .then(Mono.just(upload))
                    }
            )
}
