package com.duit.bill

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactor.awaitSingle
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
    /** The owner's own splits outside any group, newest first, with how many owe whoever paid and how many have paid them. */
    fun ownerHistory(ownerUserId: UUID): Flow<BillSummaryResponse> =
        databaseClient.sql(
            """
            SELECT b.id, b.merchant_name, b.status, b.currency, b.total_amount, b.created_at,
                   COUNT(p.id) AS participant_count,
                   COUNT(p.id) FILTER (WHERE p.is_paid) AS paid_count
            FROM bills b
            LEFT JOIN bill_participants p ON p.bill_id = b.id AND CASE
                WHEN b.paid_by_participant_id IS NULL THEN p.linked_user_id IS DISTINCT FROM b.owner_user_id
                ELSE p.id <> b.paid_by_participant_id
            END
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

    suspend fun linkParticipant(participantId: UUID, userId: UUID) {
        databaseClient.sql(
            """
            UPDATE bill_participants SET linked_user_id = :userId, expense_id = NULL, expense_occurred_at = NULL
            WHERE id = :id AND linked_user_id IS NULL
            """.trimIndent()
        ).bind("userId", userId).bind("id", participantId).fetch().rowsUpdated().awaitSingle()
        // In a group, remember the person too, so the group link recognises them on another device.
        databaseClient.sql(
            """
            UPDATE split_group_members member SET linked_user_id = :userId
            FROM bill_participants participant
            WHERE participant.id = :id AND member.id = participant.group_member_id AND member.linked_user_id IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM split_group_members other
                  WHERE other.group_id = member.group_id AND other.linked_user_id = :userId
              )
            """.trimIndent()
        ).bind("userId", userId).bind("id", participantId).fetch().rowsUpdated().awaitSingle()
    }

    suspend fun setShareExpense(participantId: UUID, expenseId: UUID, occurredAt: Instant) {
        databaseClient.sql(
            "UPDATE bill_participants SET expense_id = :expenseId, expense_occurred_at = :occurredAt WHERE id = :id"
        ).bind("expenseId", expenseId).bind("occurredAt", occurredAt).bind("id", participantId)
            .fetch().rowsUpdated().awaitSingle()
    }

    /**
     * Moves a share recorded as an expense to the new share, or removes it when nothing is owed any more.
     * An expense its owner has edited no longer matches the old share, so it is left alone.
     */
    suspend fun syncShareExpense(participant: BillParticipant, newShare: BigDecimal) {
        val expenseId = participant.expenseId ?: return
        val userId = participant.linkedUserId ?: return
        val change = if (newShare.signum() == 0) "DELETE FROM transactions t" else
            """
            UPDATE transactions t
            SET amount = :newShare, amount_myr = ROUND(:newShare * t.fx_rate, 4), version = version + 1
            """.trimIndent()
        var spec = databaseClient.sql(
            """
            $change
            WHERE t.id = :expenseId AND t.user_id = :userId AND t.amount = :oldShare
              AND t.currency = (SELECT b.currency FROM bills b WHERE b.id = :billId)
            """.trimIndent()
        ).bind("expenseId", expenseId).bind("userId", userId)
            .bind("oldShare", participant.totalOwed).bind("billId", participant.billId)
        if (newShare.signum() != 0) spec = spec.bind("newShare", newShare)
        spec.fetch().rowsUpdated().awaitSingle()
    }

    /** The QR the bill's owner added for a payer without an account. It stops with the guest link. */
    suspend fun payerQr(payer: BillParticipant): String? =
        databaseClient.sql(
            """
            SELECT qr.qr_image_url FROM bill_payer_qrs qr JOIN bills b ON b.id = qr.bill_id
            WHERE qr.bill_id = :billId AND qr.participant_id = :participantId AND b.expires_at > NOW()
            """.trimIndent()
        ).bind("billId", payer.billId).bind("participantId", requireNotNull(payer.id))
            .map { row, _ -> requireNotNull(row.get("qr_image_url", String::class.java)) }
            .one()
            .awaitSingleOrNull()

    suspend fun addPayerQr(billId: UUID, participantId: UUID, qrImageUrl: String) {
        databaseClient.sql(
            "INSERT INTO bill_payer_qrs (bill_id, participant_id, qr_image_url) VALUES (:billId, :participantId, :qrImageUrl)"
        ).bind("billId", billId).bind("participantId", participantId).bind("qrImageUrl", qrImageUrl)
            .fetch().rowsUpdated().awaitSingle()
    }

    suspend fun removePayerQr(billId: UUID) {
        databaseClient.sql("DELETE FROM bill_payer_qrs WHERE bill_id = :billId").bind("billId", billId)
            .fetch().rowsUpdated().awaitSingle()
    }

    suspend fun removeEndedPayerQrs() {
        databaseClient.sql(
            "DELETE FROM bill_payer_qrs qr USING bills b WHERE b.id = qr.bill_id AND (b.expires_at <= NOW() OR b.status IN ('expired', 'closed'))"
        ).fetch().rowsUpdated().awaitSingle()
    }

    /** The rate its owner typed for the whole group, if any. */
    suspend fun groupFxRate(groupId: UUID): BigDecimal? =
        databaseClient.sql("SELECT fx_rate FROM split_groups WHERE id = :groupId AND fx_rate IS NOT NULL")
            .bind("groupId", groupId)
            .map { row, _ -> requireNotNull(row.get("fx_rate", BigDecimal::class.java)) }
            .one()
            .awaitSingleOrNull()

    suspend fun currentTimestamp(): Instant =
        databaseClient.sql("SELECT CURRENT_TIMESTAMP")
            .map { row, _ -> requireNotNull(row.get(0, Instant::class.java)) }
            .one()
            .awaitSingleOrNull()
            ?: Instant.now()
}
