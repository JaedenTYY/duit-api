package com.duit.anomaly

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.springframework.stereotype.Service
import com.fasterxml.jackson.module.kotlin.readValue
import java.util.UUID

@Service
class AnomalyAlertService(
    private val anomalyAlertRepository: AnomalyAlertRepository,
    private val objectMapper: com.fasterxml.jackson.databind.ObjectMapper
) {
    fun getUserAnomalies(userId: UUID): Flow<AnomalyAlertResponse> {
        return anomalyAlertRepository.findByUserIdOrderByCreatedAtDesc(userId)
            .map { alert ->
                // Basic feature translation to English based on feature keys
                val featuresStr = alert.features.asString()
                val featureMap = try {
                    objectMapper.readValue<Map<String, Double>>(featuresStr)
                } catch (e: Exception) {
                    emptyMap()
                }

                val reason = featureMap.entries.maxByOrNull { it.value }?.let { entry ->
                    when (entry.key) {
                        "amount_z_score" -> "Unusually high amount for this merchant"
                        "hour_of_day_anomaly" -> "Occurred at an unusual time of day"
                        "category_mismatch_score" -> "Category doesn't match typical habits"
                        else -> "Algorithm detected unusual patterns"
                    }
                } ?: "Unusual spending pattern detected"

                AnomalyAlertResponse(
                    id = alert.id ?: error("Alert ID is null"),
                    transactionId = alert.transactionId,
                    reason = reason,
                    status = alert.status,
                    createdAt = alert.createdAt ?: java.time.Instant.now()
                )
            }
    }

    suspend fun resolveAlert(alertId: UUID, userId: UUID, request: ResolveAnomalyRequest): AnomalyAlertResponse {
        if (request.status !in setOf("confirmed", "dismissed")) {
            throw RuntimeException("Anomaly status must be either confirmed or dismissed")
        }

        val updated = anomalyAlertRepository.updateStatus(alertId, userId, request.status)
            ?: throw RuntimeException("Alert not found")

        return AnomalyAlertResponse(
            id = updated.id ?: error("Alert ID is null"),
            transactionId = updated.transactionId,
            reason = "Resolved",
            status = updated.status,
            createdAt = updated.createdAt ?: java.time.Instant.now()
        )
    }
}
