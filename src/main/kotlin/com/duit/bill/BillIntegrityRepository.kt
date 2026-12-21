package com.duit.bill

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Repository
class BillIntegrityRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun lockUser(userId: UUID) {
        databaseClient.sql("SELECT id FROM users WHERE id = :userId FOR UPDATE")
            .bind("userId", userId)
            .map { row, _ -> requireNotNull(row.get("id", UUID::class.java)) }
            .one()
            .awaitSingleOrNull()
            ?: throw BillNotFoundException()
    }

    // shortcut: newest 50 only, no paging; add a (created_at, id) cursor if someone splits more than that.
    /** The owner's own splits outside any group, newest first, with who joined and who has paid. */
    fun ownerHistory(ownerUserId: UUID): Flow<BillSummaryResponse> =
        databaseClient.sql(
            """
            SELECT b.id, b.merchant_name, b.status, b.currency, b.total_amount, b.created_at,
                   COUNT(p.id) AS participant_count,
                   COUNT(p.id) FILTER (WHERE p.is_paid) AS paid_count
            FROM bills b
            LEFT JOIN bill_participants p ON p.bill_id = b.id
            WHERE b.owner_user_id = :ownerUserId AND b.group_id IS NULL
            GROUP BY b.id
            ORDER BY b.created_at DESC, b.id DESC
            LIMIT 50
            """.trimIndent()
        )
            .bind("ownerUserId", ownerUserId)
            .map { row, _ ->
                BillSummaryResponse(
                    id = requireNotNull(row.get("id", UUID::class.java)),
                    merchantName = row.get("merchant_name", String::class.java),
                    status = requireNotNull(row.get("status", String::class.java)),
                    currency = requireNotNull(row.get("currency", String::class.java)),
                    totalAmount = requireNotNull(row.get("total_amount", BigDecimal::class.java)).toPlainString(),
                    participantCount = requireNotNull(row.get("participant_count", java.lang.Long::class.java)).toInt(),
                    paidCount = requireNotNull(row.get("paid_count", java.lang.Long::class.java)).toInt(),
                    createdAt = requireNotNull(row.get("created_at", Instant::class.java))
                )
            }
            .all()
            .asFlow()

    suspend fun currentTimestamp(): Instant =
        databaseClient.sql("SELECT CURRENT_TIMESTAMP")
            .map { row, _ -> requireNotNull(row.get(0, Instant::class.java)) }
            .one()
            .awaitSingleOrNull()
            ?: Instant.now()
}
