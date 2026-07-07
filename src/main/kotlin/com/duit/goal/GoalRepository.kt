package com.duit.goal

import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import kotlinx.coroutines.flow.Flow
import java.util.UUID

interface GoalRepository : CoroutineCrudRepository<Goal, UUID> {
    fun findByUserId(userId: UUID): Flow<Goal>
}
