package com.duit.insight

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Repository
class TransactionInsightAggregationRepository(
    private val databaseClient: DatabaseClient
) {
    fun total(userId: UUID, from: Instant, to: Instant): Mono<PeriodTotal> =
        databaseClient.sql(
            """
            SELECT COALESCE(SUM(personal_amount_myr), 0) AS total,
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
                PeriodTotal(
                    total = row.get("total", BigDecimal::class.java) ?: BigDecimal.ZERO,
                    transactionCount = row.get("transaction_count", java.lang.Long::class.java)?.toLong() ?: 0L
                )
            }
            .one()

    fun categoryTotals(userId: UUID, from: Instant, to: Instant): Flux<CategoryTotal> =
        databaseClient.sql(
            """
            SELECT COALESCE(c.name, 'Other') AS category_name,
                   SUM(t.personal_amount_myr) AS amount
            FROM transaction_spending t
            LEFT JOIN categories c ON c.id = t.category_id
            WHERE t.user_id = :userId
              AND t.occurred_at >= :from
              AND t.occurred_at < :to
            GROUP BY COALESCE(c.name, 'Other')
            ORDER BY amount DESC, category_name ASC
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                CategoryTotal(
                    categoryName = row.get("category_name", String::class.java) ?: "Other",
                    amount = row.get("amount", BigDecimal::class.java) ?: BigDecimal.ZERO
                )
            }
            .all()

    fun merchantTotals(userId: UUID, from: Instant, to: Instant): Flux<MerchantTotal> =
        databaseClient.sql(
            """
            SELECT COALESCE(m.name, 'Unknown merchant') AS merchant_name,
                   SUM(t.personal_amount_myr) AS amount
            FROM transaction_spending t
            LEFT JOIN merchants m ON m.id = t.merchant_id
            WHERE t.user_id = :userId
              AND t.occurred_at >= :from
              AND t.occurred_at < :to
            GROUP BY COALESCE(m.name, 'Unknown merchant')
            ORDER BY amount DESC, merchant_name ASC
            LIMIT 5
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                MerchantTotal(
                    merchantName = row.get("merchant_name", String::class.java) ?: "Unknown merchant",
                    amount = row.get("amount", BigDecimal::class.java) ?: BigDecimal.ZERO
                )
            }
            .all()

    fun largestTransactions(userId: UUID, from: Instant, to: Instant): Flux<LargestTransaction> =
        databaseClient.sql(
            """
            SELECT COALESCE(m.name, 'Unknown merchant') AS merchant_name,
                   COALESCE(c.name, 'Other') AS category_name,
                   t.personal_amount_myr AS amount_myr,
                   t.occurred_at
            FROM transaction_spending t
            LEFT JOIN merchants m ON m.id = t.merchant_id
            LEFT JOIN categories c ON c.id = t.category_id
            WHERE t.user_id = :userId
              AND t.occurred_at >= :from
              AND t.occurred_at < :to
            ORDER BY t.personal_amount_myr DESC, t.occurred_at DESC, t.id DESC
            LIMIT 5
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                LargestTransaction(
                    merchantName = row.get("merchant_name", String::class.java) ?: "Unknown merchant",
                    categoryName = row.get("category_name", String::class.java) ?: "Other",
                    amount = row.get("amount_myr", BigDecimal::class.java) ?: BigDecimal.ZERO,
                    occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java))
                )
            }
            .all()

    /** Every expense that cost this user something. A bill friends covered in full is left out. */
    fun expenses(userId: UUID, from: Instant, to: Instant): Flux<InsightWeekExpense> =
        databaseClient.sql(
            """
            SELECT s.id,
                   COALESCE(m.name, NULLIF(t.description, ''), 'Unknown merchant') AS name,
                   COALESCE(c.name, 'Other') AS category_name,
                   s.personal_amount_myr,
                   s.occurred_at
            FROM transaction_spending s
            JOIN transactions t ON t.id = s.id AND t.occurred_at = s.occurred_at
            LEFT JOIN merchants m ON m.id = s.merchant_id
            LEFT JOIN categories c ON c.id = s.category_id
            WHERE s.user_id = :userId
              AND s.occurred_at >= :from
              AND s.occurred_at < :to
              AND s.personal_amount_myr > 0
            ORDER BY s.personal_amount_myr DESC, s.occurred_at DESC, s.id DESC
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                InsightWeekExpense(
                    id = requireNotNull(row.get("id", UUID::class.java)),
                    name = requireNotNull(row.get("name", String::class.java)),
                    categoryName = requireNotNull(row.get("category_name", String::class.java)),
                    amount = requireNotNull(row.get("personal_amount_myr", BigDecimal::class.java)).toPlainString(),
                    occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java))
                )
            }
            .all()

    fun billSettlementAggregate(userId: UUID, from: Instant, to: Instant): Mono<BillSettlementAggregate> =
        databaseClient.sql(
            """
            SELECT COUNT(DISTINCT b.id) AS bills_created,
                   COUNT(bp.id) AS participants,
                   COUNT(bp.id) FILTER (WHERE bp.is_paid) AS paid_participants,
                   COALESCE(SUM(bp.total_owed) FILTER (WHERE bp.is_paid), 0) AS settled_amount,
                   COALESCE(SUM(bp.total_owed) FILTER (WHERE NOT bp.is_paid), 0) AS outstanding_amount
            FROM bills b
            -- Only what friends owe this user: not their own share, and not bills someone else paid.
            LEFT JOIN bill_participants bp ON bp.bill_id = b.id
                AND bp.linked_user_id IS DISTINCT FROM b.owner_user_id
                AND b.paid_by_participant_id IS NULL
                AND NOT EXISTS (
                    SELECT 1 FROM split_group_members payer
                    WHERE payer.id = b.paid_by_member_id AND payer.linked_user_id IS DISTINCT FROM b.owner_user_id
                )
            WHERE b.owner_user_id = :userId
              AND b.created_at >= :from
              AND b.created_at < :to
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("from", from)
            .bind("to", to)
            .map { row, _ ->
                BillSettlementAggregate(
                    billsCreated = row.get("bills_created", java.lang.Long::class.java)?.toLong() ?: 0L,
                    participants = row.get("participants", java.lang.Long::class.java)?.toLong() ?: 0L,
                    paidParticipants = row.get("paid_participants", java.lang.Long::class.java)?.toLong() ?: 0L,
                    settledAmount = row.get("settled_amount", BigDecimal::class.java) ?: BigDecimal.ZERO,
                    outstandingAmount = row.get("outstanding_amount", BigDecimal::class.java) ?: BigDecimal.ZERO
                )
            }
            .one()
            .filter { it.billsCreated > 0 }
}

@Repository
class InsightRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {
    fun save(
        userId: UUID,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        content: WeeklyInsightContent
    ): Mono<Insight> {
        val json = objectMapper.writeValueAsString(content)
        return databaseClient.sql(
            """
            INSERT INTO insights (user_id, period_start, period_end, content)
            VALUES (:userId, :periodStart, :periodEnd, CAST(:content AS JSONB))
            ON CONFLICT (user_id, period_start, period_end)
            DO UPDATE SET content = EXCLUDED.content, generated_at = NOW()
            RETURNING id, user_id, period_start, period_end, content::text AS content, generated_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("periodStart", periodStart)
            .bind("periodEnd", periodEnd)
            .bind("content", json)
            .map(::mapInsight)
            .one()
    }

    fun findLatestByUserId(userId: UUID): Mono<Insight> =
        databaseClient.sql(
            """
            SELECT id, user_id, period_start, period_end, content::text AS content, generated_at
            FROM insights
            WHERE user_id = :userId
            ORDER BY generated_at DESC
            LIMIT 1
            """.trimIndent()
        )
            .bind("userId", userId)
            .map(::mapInsight)
            .one()

    fun findByIdAndUserId(id: UUID, userId: UUID): Mono<Insight> =
        databaseClient.sql(
            """
            SELECT id, user_id, period_start, period_end, content::text AS content, generated_at
            FROM insights
            WHERE id = :id AND user_id = :userId
            """.trimIndent()
        )
            .bind("id", id)
            .bind("userId", userId)
            .map(::mapInsight)
            .one()

    fun findByUserId(userId: UUID): Flux<Insight> =
        databaseClient.sql(
            """
            SELECT id, user_id, period_start, period_end, content::text AS content, generated_at
            FROM insights
            WHERE user_id = :userId
            ORDER BY generated_at DESC
            LIMIT 20
            """.trimIndent()
        )
            .bind("userId", userId)
            .map(::mapInsight)
            .all()

    private fun mapInsight(row: io.r2dbc.spi.Row, metadata: io.r2dbc.spi.RowMetadata): Insight {
        @Suppress("UNUSED_VARIABLE")
        val ignored = metadata
        return Insight(
            id = requireNotNull(row.get("id", UUID::class.java)),
            userId = requireNotNull(row.get("user_id", UUID::class.java)),
            periodStart = requireNotNull(row.get("period_start", LocalDate::class.java)),
            periodEnd = requireNotNull(row.get("period_end", LocalDate::class.java)),
            content = objectMapper.readValue(
                requireNotNull(row.get("content", String::class.java)),
                WeeklyInsightContent::class.java
            ),
            generatedAt = requireNotNull(row.get("generated_at", Instant::class.java))
        )
    }
}
