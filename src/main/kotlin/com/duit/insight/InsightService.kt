package com.duit.insight

import kotlinx.coroutines.flow.Flow
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class InsightService(private val insightRepository: InsightRepository) {
    fun getUserInsights(userId: UUID): Flow<Insight> {
        return insightRepository.findByUserIdOrderByPeriodStartDesc(userId)
    }
}
