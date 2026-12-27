package com.duit.transaction

import kotlinx.coroutines.flow.Flow
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

interface TransactionRepository : CoroutineCrudRepository<Transaction, UUID> {

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdFirstPage(userId: UUID, limit: Int): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND (occurred_at < :cursor OR (occurred_at = :cursor AND id < :cursorId)) 
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdCursor(userId: UUID, cursor: Instant, cursorId: UUID, limit: Int): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND occurred_at >= :from 
        AND occurred_at < :to
        ORDER BY occurred_at DESC
    """)
    fun findByUserIdInRange(userId: UUID, from: Instant, to: Instant): Flow<Transaction>

    suspend fun findByIdAndUserId(id: UUID, userId: UUID): Transaction?

    suspend fun findByIdAndOccurredAtAndUserId(id: UUID, occurredAt: Instant, userId: UUID): Transaction?
}

@Repository
class TransactionMutationRepository(private val databaseClient: DatabaseClient) {
    fun findForUpdate(id: UUID, userId: UUID): Mono<Transaction> = databaseClient.sql(
        """
        SELECT * FROM transactions
        WHERE id = :id AND user_id = :userId
        FOR UPDATE
        """.trimIndent()
    )
        .bind("id", id)
        .bind("userId", userId)
        .map(::mapTransaction)
        .one()

    fun update(existing: Transaction, updated: Transaction, expectedVersion: Long): Mono<Transaction> {
        var spec = databaseClient.sql(
            """
            UPDATE transactions
            SET amount = :amount,
                currency = :currency,
                amount_myr = :amountMyr,
                fx_rate = :fxRate,
                merchant_id = :merchantId,
                category_id = :categoryId,
                description = :description,
                occurred_at = :newOccurredAt,
                version = version + 1
            WHERE id = :id
              AND user_id = :userId
              AND occurred_at = :oldOccurredAt
              AND version = :expectedVersion
            RETURNING *
            """.trimIndent()
        )
            .bind("amount", updated.amount)
            .bind("currency", updated.currency)
            .bind("amountMyr", updated.amountMyr)
            .bind("fxRate", updated.fxRate)
            .bind("newOccurredAt", updated.occurredAt)
            .bind("id", requireNotNull(existing.id))
            .bind("userId", existing.userId)
            .bind("oldOccurredAt", existing.occurredAt)
            .bind("expectedVersion", expectedVersion)
        spec = updated.merchantId?.let { spec.bind("merchantId", it) }
            ?: spec.bindNull("merchantId", UUID::class.java)
        spec = updated.categoryId?.let { spec.bind("categoryId", it) }
            ?: spec.bindNull("categoryId", UUID::class.java)
        spec = updated.description?.let { spec.bind("description", it) }
            ?: spec.bindNull("description", String::class.java)
        return spec.map(::mapTransaction).one()
    }

    suspend fun moveOccurredAt(
        existing: Transaction,
        updated: Transaction,
        expectedVersion: Long
    ): Transaction? {
        require(existing.occurredAt != updated.occurredAt)
        var spec = databaseClient.sql(
            """
            INSERT INTO transactions (
                id, user_id, amount, currency, amount_myr, fx_rate,
                merchant_id, category_id, description, source,
                occurred_at, version, created_at
            )
            SELECT id, user_id, :amount, :currency, :amountMyr, :fxRate,
                   :merchantId, :categoryId, :description, source,
                   :newOccurredAt, version + 1, created_at
            FROM transactions
            WHERE id = :id
              AND user_id = :userId
              AND occurred_at = :oldOccurredAt
              AND version = :expectedVersion
            RETURNING *
            """.trimIndent()
        )
            .bind("amount", updated.amount)
            .bind("currency", updated.currency)
            .bind("amountMyr", updated.amountMyr)
            .bind("fxRate", updated.fxRate)
            .bind("newOccurredAt", updated.occurredAt)
            .bind("id", requireNotNull(existing.id))
            .bind("userId", existing.userId)
            .bind("oldOccurredAt", existing.occurredAt)
            .bind("expectedVersion", expectedVersion)
        spec = updated.merchantId?.let { spec.bind("merchantId", it) }
            ?: spec.bindNull("merchantId", UUID::class.java)
        spec = updated.categoryId?.let { spec.bind("categoryId", it) }
            ?: spec.bindNull("categoryId", UUID::class.java)
        spec = updated.description?.let { spec.bind("description", it) }
            ?: spec.bindNull("description", String::class.java)
        val inserted = spec.map(::mapTransaction).one().awaitSingleOrNull() ?: return null

        relinkPartitionCopies(existing, inserted)
        val deleted = databaseClient.sql(
            """
            DELETE FROM transactions
            WHERE id = :id AND user_id = :userId
              AND occurred_at = :oldOccurredAt AND version = :expectedVersion
            """.trimIndent()
        )
            .bind("id", requireNotNull(existing.id))
            .bind("userId", existing.userId)
            .bind("oldOccurredAt", existing.occurredAt)
            .bind("expectedVersion", expectedVersion)
            .fetch().rowsUpdated().awaitSingle()
        check(deleted == 1L) { "Transaction partition move lost its locked source row" }
        return inserted
    }

    private data class PartitionCopy(
        val table: String,
        val idColumn: String = "transaction_id",
        val timeColumn: String = "transaction_occurred_at",
        val userColumn: String = "user_id"
    )

    private suspend fun relinkPartitionCopies(existing: Transaction, inserted: Transaction) {
        val transactionId = requireNotNull(existing.id)
        listOf(
            PartitionCopy("anomaly_transaction_scores"),
            PartitionCopy("anomaly_alerts"),
            PartitionCopy("receipt_extractions"),
            PartitionCopy("statement_rows"),
            PartitionCopy("email_extractions"),
            PartitionCopy("bills", "source_transaction_id", "source_transaction_occurred_at", "owner_user_id"),
            PartitionCopy("bill_participants", "expense_id", "expense_occurred_at", "linked_user_id")
        ).forEach { (table, idColumn, timeColumn, userColumn) ->
            databaseClient.sql(
                """
                UPDATE $table
                SET $timeColumn = :newOccurredAt
                WHERE $idColumn = :transactionId
                  AND $timeColumn = :oldOccurredAt
                  AND $userColumn = :userId
                """.trimIndent()
            )
                .bind("newOccurredAt", inserted.occurredAt)
                .bind("transactionId", transactionId)
                .bind("oldOccurredAt", existing.occurredAt)
                .bind("userId", existing.userId)
                .fetch().rowsUpdated().awaitSingle()
        }
    }

    fun delete(existing: Transaction, expectedVersion: Long): Mono<Long> = databaseClient.sql(
        """
        DELETE FROM transactions
        WHERE id = :id
          AND user_id = :userId
          AND occurred_at = :occurredAt
          AND version = :expectedVersion
        """.trimIndent()
    )
        .bind("id", requireNotNull(existing.id))
        .bind("userId", existing.userId)
        .bind("occurredAt", existing.occurredAt)
        .bind("expectedVersion", expectedVersion)
        .fetch()
        .rowsUpdated()

    private fun mapTransaction(
        row: io.r2dbc.spi.Row,
        @Suppress("UNUSED_PARAMETER") metadata: io.r2dbc.spi.RowMetadata
    ) = Transaction(
        id = requireNotNull(row.get("id", UUID::class.java)),
        userId = requireNotNull(row.get("user_id", UUID::class.java)),
        amount = requireNotNull(row.get("amount", BigDecimal::class.java)),
        currency = requireNotNull(row.get("currency", String::class.java)),
        amountMyr = requireNotNull(row.get("amount_myr", BigDecimal::class.java)),
        fxRate = requireNotNull(row.get("fx_rate", BigDecimal::class.java)),
        merchantId = row.get("merchant_id", UUID::class.java),
        categoryId = row.get("category_id", UUID::class.java),
        description = row.get("description", String::class.java),
        source = requireNotNull(row.get("source", String::class.java)),
        occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java)),
        version = requireNotNull(row.get("version", java.lang.Long::class.java)).toLong(),
        createdAt = requireNotNull(row.get("created_at", Instant::class.java))
    )
}

data class MonthlyTotalAggregate(
    val total: BigDecimal,
    val transactionCount: Long,
    // What left your account, including friends' shares of bills you paid.
    val paidOut: BigDecimal = total
)

data class MonthlyCategoryAggregate(
    val categoryId: UUID?,
    val categoryName: String,
    val categoryIcon: String?,
    val categoryColor: String?,
    val total: BigDecimal,
    val transactionCount: Long
)

@Repository
class TransactionSummaryRepository(private val databaseClient: DatabaseClient) {
    /** Your own part of each of these expenses in ringgit. One that is not spending, such as a transfer, is left out. */
    fun personalAmounts(transactions: List<Transaction>): Mono<Map<UUID, BigDecimal>> {
        if (transactions.isEmpty()) return Mono.just(emptyMap())
        return databaseClient.sql(
            """
            SELECT id, personal_amount_myr FROM transaction_spending
            WHERE user_id = :userId AND id IN (:ids) AND occurred_at BETWEEN :from AND :to
            """.trimIndent()
        )
            .bind("userId", transactions.first().userId)
            .bind("ids", transactions.map { requireNotNull(it.id) })
            .bind("from", transactions.minOf { it.occurredAt })
            .bind("to", transactions.maxOf { it.occurredAt })
            .map { row, _ ->
                requireNotNull(row.get("id", UUID::class.java)) to requireNotNull(row.get("personal_amount_myr", BigDecimal::class.java))
            }
            .all()
            .collectMap({ it.first }, { it.second })
    }

    fun total(userId: UUID, from: Instant, to: Instant): Mono<MonthlyTotalAggregate> =
        databaseClient.sql(
            """
            SELECT COALESCE(SUM(personal_amount_myr), 0) AS total,
                   COALESCE(SUM(amount_myr), 0) AS paid_out,
                   COUNT(*) AS transaction_count
            FROM transaction_spending
            WHERE user_id = :userId
              AND occurred_at >= :from
              AND occurred_at < :to
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                MonthlyTotalAggregate(
                    total = row.get("total", BigDecimal::class.java) ?: BigDecimal.ZERO,
                    transactionCount = row.get("transaction_count", java.lang.Long::class.java)?.toLong() ?: 0L,
                    paidOut = row.get("paid_out", BigDecimal::class.java) ?: BigDecimal.ZERO
                )
            }
            .one()

    fun categoryTotals(userId: UUID, from: Instant, to: Instant): Flux<MonthlyCategoryAggregate> =
        databaseClient.sql(
            """
            SELECT c.id AS category_id,
                   COALESCE(c.name, 'Other') AS category_name,
                   c.icon AS category_icon,
                   c.color AS category_color,
                   SUM(t.personal_amount_myr) AS total,
                   COUNT(*) AS transaction_count
            FROM transaction_spending t
            LEFT JOIN categories c ON c.id = t.category_id
            WHERE t.user_id = :userId
              AND t.occurred_at >= :from
              AND t.occurred_at < :to
            GROUP BY c.id, c.name, c.icon, c.color
            ORDER BY total DESC, category_name ASC, category_id ASC NULLS LAST
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                MonthlyCategoryAggregate(
                    categoryId = row.get("category_id", UUID::class.java),
                    categoryName = row.get("category_name", String::class.java) ?: "Other",
                    categoryIcon = row.get("category_icon", String::class.java),
                    categoryColor = row.get("category_color", String::class.java),
                    total = row.get("total", BigDecimal::class.java) ?: BigDecimal.ZERO,
                    transactionCount = row.get("transaction_count", java.lang.Long::class.java)?.toLong() ?: 0L
                )
            }
            .all()
}
