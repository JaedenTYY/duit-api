package com.duit.privacy

import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Mono
import java.util.Optional
import java.util.UUID

data class AccountDeletionReferences(
    val encryptedGmailRefreshToken: String?,
    val encryptedDriveRefreshToken: String? = null
)

@Repository
class AccountDeletionRepository(
    private val databaseClient: DatabaseClient
) {
    fun references(userId: UUID): Mono<AccountDeletionReferences> =
        refreshToken("gmail_connections", userId).zipWith(refreshToken("drive_connections", userId))
            .map { AccountDeletionReferences(it.t1.orElse(null), it.t2.orElse(null)) }

    private fun refreshToken(table: String, userId: UUID): Mono<Optional<String>> {
        require(table in setOf("gmail_connections", "drive_connections"))
        return databaseClient.sql("SELECT encrypted_refresh_token FROM $table WHERE user_id = :userId")
            .bind("userId", userId)
            .map { row, _ -> Optional.ofNullable(row.get("encrypted_refresh_token", String::class.java)) }
            .one()
            .defaultIfEmpty(Optional.empty())
    }

    fun deleteGraph(userId: UUID): Mono<AccountDeletionCounts> =
        lockUser(userId).then(deleteOwned("receipt_extractions", userId))
            .flatMap { receiptExtractions ->
                deleteOwned("statement_uploads", userId).thenReturn(receiptExtractions)
            }
            .flatMap { receiptExtractions ->
                deleteOwned("email_extractions", userId).thenReturn(receiptExtractions)
            }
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

    private fun lockUser(userId: UUID): Mono<Void> = databaseClient.sql(
        "SELECT id FROM users WHERE id = :userId FOR UPDATE"
    )
        .bind("userId", userId)
        .map { row, _ -> requireNotNull(row.get("id", UUID::class.java)) }
        .one()
        .switchIfEmpty(Mono.error(PrivacyConflictException()))
        .then()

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
            "statement_uploads",
            "email_extractions",
            "insights",
            "anomaly_alerts",
            "transactions"
        )
    }
}
