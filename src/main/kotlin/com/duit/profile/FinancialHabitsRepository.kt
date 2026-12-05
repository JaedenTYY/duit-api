package com.duit.profile

import io.r2dbc.spi.Row
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

@Repository
class FinancialHabitsRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun findByUserId(userId: UUID): FinancialHabitsResponse? = databaseClient.sql(
        "SELECT $COLUMNS FROM user_financial_habits WHERE user_id = :userId"
    )
        .bind("userId", userId)
        .map { row, _ -> row.toResponse() }
        .one()
        .awaitSingleOrNull()

    // Single-statement upsert: concurrent saves from two tabs cannot create duplicates.
    suspend fun upsert(userId: UUID, request: SaveFinancialHabitsRequest): FinancialHabitsResponse = databaseClient.sql(
        """
        INSERT INTO user_financial_habits (
            user_id, payment_method, income_cycle, top_spend_area, split_frequency, primary_goal
        ) VALUES (
            :userId, :paymentMethod, :incomeCycle, :topSpendArea, :splitFrequency, :primaryGoal
        )
        ON CONFLICT (user_id) DO UPDATE SET
            payment_method = EXCLUDED.payment_method,
            income_cycle = EXCLUDED.income_cycle,
            top_spend_area = EXCLUDED.top_spend_area,
            split_frequency = EXCLUDED.split_frequency,
            primary_goal = EXCLUDED.primary_goal,
            updated_at = NOW()
        RETURNING $COLUMNS
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("paymentMethod", requireNotNull(request.paymentMethod).name)
        .bind("incomeCycle", requireNotNull(request.incomeCycle).name)
        .bind("topSpendArea", requireNotNull(request.topSpendArea).name)
        .bind("splitFrequency", requireNotNull(request.splitFrequency).name)
        .bind("primaryGoal", requireNotNull(request.primaryGoal).name)
        .map { row, _ -> row.toResponse() }
        .one()
        .awaitSingle()

    private fun Row.toResponse() = FinancialHabitsResponse(
        paymentMethod = PaymentMethod.valueOf(string("payment_method")),
        incomeCycle = IncomeCycle.valueOf(string("income_cycle")),
        topSpendArea = SpendArea.valueOf(string("top_spend_area")),
        splitFrequency = SplitFrequency.valueOf(string("split_frequency")),
        primaryGoal = FinancialGoal.valueOf(string("primary_goal")),
        createdAt = requireNotNull(get("created_at", Instant::class.java)),
        updatedAt = requireNotNull(get("updated_at", Instant::class.java))
    )

    private fun Row.string(column: String) = requireNotNull(get(column, String::class.java))

    private companion object {
        const val COLUMNS =
            "payment_method, income_cycle, top_spend_area, split_frequency, primary_goal, created_at, updated_at"
    }
}
