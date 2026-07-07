package com.duit.goal

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class CreateGoalRequest(
    val type: GoalType,
    val name: String,
    val targetAmount: BigDecimal,
    val currency: String = "MYR",
    val categoryId: UUID? = null,
    val startDate: LocalDate,
    val endDate: LocalDate? = null
)

data class GoalResponse(
    val id: UUID,
    val type: GoalType,
    val name: String,
    val targetAmount: String,
    val currentAmount: String,
    val currency: String,
    val categoryId: UUID?,
    val startDate: LocalDate,
    val endDate: LocalDate?,
    val percentage: Double
)

fun Goal.toResponse() = GoalResponse(
    id = this.id!!,
    type = this.type,
    name = this.name,
    targetAmount = this.targetAmount.toPlainString(),
    currentAmount = this.currentAmount.toPlainString(),
    currency = this.currency,
    categoryId = this.categoryId,
    startDate = this.startDate,
    endDate = this.endDate,
    percentage = if (this.targetAmount > BigDecimal.ZERO) 
                    (this.currentAmount.toDouble() / this.targetAmount.toDouble()) * 100 
                 else 0.0
)
