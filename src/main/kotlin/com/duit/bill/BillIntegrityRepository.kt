package com.duit.bill

import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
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

    suspend fun currentTimestamp(): Instant =
        databaseClient.sql("SELECT CURRENT_TIMESTAMP")
            .map { row, _ -> requireNotNull(row.get(0, Instant::class.java)) }
            .one()
            .awaitSingleOrNull()
            ?: Instant.now()
}
