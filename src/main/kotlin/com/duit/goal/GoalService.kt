package com.duit.goal

import com.duit.transaction.TransactionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.ZoneOffset
import java.util.UUID

@Service
class GoalService(
    private val goalRepository: GoalRepository,
    private val transactionRepository: TransactionRepository
) {

    suspend fun createGoal(userId: UUID, req: CreateGoalRequest): Goal {
        val goal = Goal(
            userId = userId,
            type = req.type,
            name = req.name,
            targetAmount = req.targetAmount,
            currentAmount = BigDecimal.ZERO,
            currency = req.currency,
            categoryId = req.categoryId,
            startDate = req.startDate,
            endDate = req.endDate
        )
        return goalRepository.save(goal)
    }

    suspend fun getGoals(userId: UUID): Flow<GoalResponse> {
        return goalRepository.findByUserId(userId).map { goal ->
            var calculatedCurrentAmount = goal.currentAmount

            if (goal.type == GoalType.BUDGET) {
                // Calculate budget from transactions in range
                val startInstant = goal.startDate.atStartOfDay(ZoneOffset.UTC).toInstant()
                
                // If endDate is null, we assume end of the current month
                val endInstant = goal.endDate?.plusDays(1)?.atStartOfDay(ZoneOffset.UTC)?.toInstant() 
                    ?: goal.startDate.plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant()

                val txs = transactionRepository.findByUserIdInRange(userId, startInstant, endInstant).toList()
                
                // Sum amounts for the category (or all if categoryId is null)
                val totalSpent = txs
                    .filter { goal.categoryId == null || it.categoryId == goal.categoryId }
                    .sumOf { it.amount }
                
                calculatedCurrentAmount = totalSpent
            }

            goal.copy(currentAmount = calculatedCurrentAmount).toResponse()
        }
    }

    suspend fun deleteGoal(userId: UUID, goalId: UUID) {
        val goal = goalRepository.findById(goalId) ?: throw IllegalArgumentException("Goal not found")
        if (goal.userId != userId) throw IllegalArgumentException("Unauthorized")
        goalRepository.delete(goal)
    }
}
