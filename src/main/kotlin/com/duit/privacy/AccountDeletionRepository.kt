package com.duit.privacy

import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

data class AccountDeletionReferences(
    val encryptedGmailRefreshToken: String?
)

@Repository
class AccountDeletionRepository(
    private val databaseClient: DatabaseClient
) {
    fun references(userId: UUID): Mono<AccountDeletionReferences> =
        databaseClient.sql(
            """
            SELECT encrypted_refresh_token
            FROM gmail_connections
            WHERE user_id = :userId
            """.trimIndent()
        )
            .bind("userId", userId)
            .map { row, _ ->
                AccountDeletionReferences(
                    encryptedGmailRefreshToken =
                        row.get("encrypted_refresh_token", String::class.java)
                )
            }
            .one()
            .defaultIfEmpty(AccountDeletionReferences(null))

    fun deleteGraph(userId: UUID): Mono<AccountDeletionCounts> =
        deleteOwned("receipt_extractions", userId)
            .flatMap { receiptExtractions ->
                deleteOwned("insights", userId).map { receiptExtractions to it }
            }
            .flatMap { (receiptExtractions, insights) ->
                deleteOwned("anomaly_alerts", userId)
                    .map { Triple(receiptExtractions, insights, it) }
            }
            .flatMap { (receiptExtractions, insights, anomalyAlerts) ->
                deleteOwned("transactions", userId).map { transactions ->
                    AccountDeletionCounts(
                        receiptExtractions = receiptExtractions,
                        insights = insights,
                        anomalyAlerts = anomalyAlerts,
                        transactions = transactions,
                        users = 0
                    )
                }
            }
            .flatMap { counts ->
                databaseClient.sql("DELETE FROM users WHERE id = :userId")
                    .bind("userId", userId)
                    .fetch()
                    .rowsUpdated()
                    .flatMap { users ->
                        if (users == 1L) Mono.just(counts.copy(users = users))
                        else Mono.error(PrivacyConflictException())
                    }
            }

    fun deleteExpiredGuestBills(cutoff: Instant): Mono<Long> =
        databaseClient.sql(
            """
            DELETE FROM bills
            WHERE expires_at < :cutoff
            """.trimIndent()
        )
            .bind("cutoff", cutoff)
            .fetch()
            .rowsUpdated()

    private fun deleteOwned(table: String, userId: UUID): Mono<Long> {
        require(table in EXPLICIT_USER_TABLES)
        return databaseClient.sql("DELETE FROM $table WHERE user_id = :userId")
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
    }

    companion object {
        private val EXPLICIT_USER_TABLES = setOf(
            "receipt_extractions",
            "insights",
            "anomaly_alerts",
            "transactions"
        )
    }
}
