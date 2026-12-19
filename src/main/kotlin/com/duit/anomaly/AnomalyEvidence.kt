package com.duit.anomaly

import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Adds plain facts to alerts: the user's usual range in the category (middle half of the last 90 days),
 * their biggest purchase there in the 30 days before, and any part of the bill that was friends' share.
 * Context next to the flag, not the model's reasoning.
 */
@Service
class AnomalyEvidenceService(private val databaseClient: DatabaseClient) {
    suspend fun withEvidence(userId: UUID, alerts: List<AnomalyAlertResponse>): List<AnomalyAlertResponse> {
        if (alerts.isEmpty()) return alerts
        val evidence = databaseClient.sql(
            """
            SELECT a.id,
                   usual.low, usual.high, usual.n,
                   recent.biggest,
                   a.amount_myr - COALESCE(s.personal_amount_myr, a.amount_myr) AS for_friends
            FROM transactions a
            LEFT JOIN transaction_spending s ON s.id = a.id AND s.occurred_at = a.occurred_at
            LEFT JOIN LATERAL (
                SELECT (percentile_cont(0.25) WITHIN GROUP (ORDER BY o.personal_amount_myr))::NUMERIC(12,4) AS low,
                       (percentile_cont(0.75) WITHIN GROUP (ORDER BY o.personal_amount_myr))::NUMERIC(12,4) AS high,
                       COUNT(*) AS n
                FROM transaction_spending o
                WHERE o.user_id = a.user_id
                  AND o.category_id IS NOT DISTINCT FROM a.category_id
                  AND o.occurred_at >= a.occurred_at - INTERVAL '90 days'
                  AND o.occurred_at < a.occurred_at
            ) usual ON TRUE
            LEFT JOIN LATERAL (
                SELECT MAX(o.personal_amount_myr) AS biggest
                FROM transaction_spending o
                WHERE o.user_id = a.user_id
                  AND o.category_id IS NOT DISTINCT FROM a.category_id
                  AND o.occurred_at >= a.occurred_at - INTERVAL '30 days'
                  AND o.occurred_at < a.occurred_at
            ) recent ON TRUE
            WHERE a.user_id = :userId AND a.id = ANY(:ids)
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("ids", alerts.map { it.transactionId }.distinct().toTypedArray())
            .map { row, _ ->
                val n = row.get("n", java.lang.Long::class.java)?.toInt() ?: 0
                // A range from fewer than 3 purchases says little, so it is left out.
                val enough = n >= 3
                requireNotNull(row.get("id", UUID::class.java)) to AnomalyEvidenceResponse(
                    usualLow = row.get("low", BigDecimal::class.java)?.takeIf { enough }?.let(::money),
                    usualHigh = row.get("high", BigDecimal::class.java)?.takeIf { enough }?.let(::money),
                    basedOn = n,
                    biggestRecent = row.get("biggest", BigDecimal::class.java)?.let(::money),
                    forFriends = row.get("for_friends", BigDecimal::class.java)?.takeIf { it.signum() > 0 }?.let(::money)
                )
            }
            .all()
            .collectList()
            .awaitSingle()
            .toMap()
        return alerts.map { it.copy(evidence = evidence[it.transactionId]) }
    }

    private fun money(value: BigDecimal) = value.setScale(2, RoundingMode.HALF_UP).toPlainString()
}
