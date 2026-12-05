package com.duit.profile

import io.r2dbc.spi.Row
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

@Repository
class FinancialHabitsRepository(
    private val databaseClient: DatabaseClient
) {
    fun findByUserId(userId: UUID): Mono<FinancialHabitsResponse> = databaseClient.sql(
        "SELECT $COLUMNS FROM user_financial_habits WHERE user_id = :userId"
    )
        .bind("userId", userId)
        .map { row, _ -> row.toResponse() }
        .one()

    // Single-statement upsert: concurrent saves from two tabs cannot create duplicates.
    fun upsert(userId: UUID, request: SaveFinancialHabitsRequest): Mono<FinancialHabitsResponse> = databaseClient.sql(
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
            updated_at = CASE WHEN ROW(
                user_financial_habits.payment_method, user_financial_habits.income_cycle,
                user_financial_habits.top_spend_area, user_financial_habits.split_frequency,
                user_financial_habits.primary_goal
            ) IS DISTINCT FROM ROW(
                EXCLUDED.payment_method, EXCLUDED.income_cycle, EXCLUDED.top_spend_area,
                EXCLUDED.split_frequency, EXCLUDED.primary_goal
            ) THEN NOW() ELSE user_financial_habits.updated_at END
        RETURNING $COLUMNS
        """.trimIndent()
    )
        .bind("userId", userId)
        .bindAnswer("paymentMethod", request.paymentMethod)
        .bindAnswer("incomeCycle", request.incomeCycle)
        .bindAnswer("topSpendArea", request.topSpendArea)
        .bindAnswer("splitFrequency", request.splitFrequency)
        .bindAnswer("primaryGoal", request.primaryGoal)
        .map { row, _ -> row.toResponse() }
        .one()

    private fun Row.toResponse() = FinancialHabitsResponse(
        paymentMethod = get("payment_method", String::class.java)?.let(PaymentMethod::valueOf),
        incomeCycle = get("income_cycle", String::class.java)?.let(IncomeCycle::valueOf),
        topSpendArea = get("top_spend_area", String::class.java)?.let(SpendArea::valueOf),
        splitFrequency = get("split_frequency", String::class.java)?.let(SplitFrequency::valueOf),
        primaryGoal = get("primary_goal", String::class.java)?.let(FinancialGoal::valueOf),
        createdAt = requireNotNull(get("created_at", Instant::class.java)),
        updatedAt = requireNotNull(get("updated_at", Instant::class.java))
    )

    private fun DatabaseClient.GenericExecuteSpec.bindAnswer(name: String, answer: Enum<*>?) =
        if (answer == null) bindNull(name, String::class.java) else bind(name, answer.name)

    private companion object {
        const val COLUMNS =
            "payment_method, income_cycle, top_spend_area, split_frequency, primary_goal, created_at, updated_at"
    }
}
