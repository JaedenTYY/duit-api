package com.duit.transaction

import kotlinx.coroutines.flow.Flow
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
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
}

data class MonthlyTotalAggregate(
    val total: BigDecimal,
    val transactionCount: Long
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
    fun total(userId: UUID, from: Instant, to: Instant): Mono<MonthlyTotalAggregate> =
        databaseClient.sql(
            """
            SELECT COALESCE(SUM(amount_myr), 0) AS total,
                   COUNT(*) AS transaction_count
            FROM transactions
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
                    transactionCount = row.get("transaction_count", java.lang.Long::class.java)?.toLong() ?: 0L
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
                   SUM(t.amount_myr) AS total,
                   COUNT(*) AS transaction_count
            FROM transactions t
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
