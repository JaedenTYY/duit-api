package com.duit.insight

import kotlinx.coroutines.flow.Flow
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface InsightRepository : CoroutineCrudRepository<Insight, UUID> {
    fun findByUserIdOrderByPeriodStartDesc(userId: UUID): Flow<Insight>
}
