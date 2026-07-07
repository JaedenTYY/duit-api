package com.duit.anomaly

import kotlinx.coroutines.flow.Flow
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface AnomalyAlertRepository : CoroutineCrudRepository<AnomalyAlert, UUID> {
    fun findByUserIdOrderByCreatedAtDesc(userId: UUID): Flow<AnomalyAlert>
    
    @org.springframework.data.r2dbc.repository.Query("UPDATE anomaly_alerts SET status = :status WHERE id = :id AND user_id = :userId RETURNING *")
    suspend fun updateStatus(id: UUID, userId: UUID, status: String): AnomalyAlert?
}
