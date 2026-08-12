package com.duit.bill

import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class BillIntegrityRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun lockUser(userId: UUID) {
        databaseClient.sql("SELECT id FROM users WHERE id = :userId FOR UPDATE")
            .bind("userId", userId)
            .map { row, _ -> row.get("id", UUID::class.java) }
            .one()
            .awaitSingleOrNull()
            ?: throw BillNotFoundException()
    }
}

