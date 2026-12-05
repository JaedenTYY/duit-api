package com.duit.profile

import jakarta.validation.constraints.NotNull
import java.time.Instant

enum class PaymentMethod { CASH, CARD, EWALLET, MIXED }
enum class IncomeCycle { MONTHLY, BIWEEKLY, IRREGULAR, ALLOWANCE }
enum class SpendArea { FOOD, TRANSPORT, SHOPPING, BILLS, FUN }
enum class SplitFrequency { RARELY, MONTHLY, WEEKLY }
enum class FinancialGoal { TRACK, SAVE, CATCH_UNUSUAL, SPLIT_FAIRLY }

data class SaveFinancialHabitsRequest(
    @field:NotNull val paymentMethod: PaymentMethod?,
    @field:NotNull val incomeCycle: IncomeCycle?,
    @field:NotNull val topSpendArea: SpendArea?,
    @field:NotNull val splitFrequency: SplitFrequency?,
    @field:NotNull val primaryGoal: FinancialGoal?
)

data class FinancialHabitsResponse(
    val paymentMethod: PaymentMethod,
    val incomeCycle: IncomeCycle,
    val topSpendArea: SpendArea,
    val splitFrequency: SplitFrequency,
    val primaryGoal: FinancialGoal,
    val createdAt: Instant,
    val updatedAt: Instant
)

/** `habits` is omitted until the user has answered the onboarding questions. */
data class FinancialHabitsStateResponse(
    val habits: FinancialHabitsResponse?
)
