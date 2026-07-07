package com.duit.anomaly

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import kotlinx.coroutines.flow.Flow
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/anomalies")
class AnomalyAlertController(private val anomalyAlertService: AnomalyAlertService) {

    @GetMapping
    suspend fun getAnomalies(
        @AuthenticationPrincipal userId: UUID
    ): ApiResponse<Flow<AnomalyAlertResponse>> =
        anomalyAlertService.getUserAnomalies(userId).toApiResponse()

    @PostMapping("/{alertId}/resolve")
    suspend fun resolveAnomaly(
        @PathVariable alertId: UUID,
        @AuthenticationPrincipal userId: UUID,
        @RequestBody request: ResolveAnomalyRequest
    ): ApiResponse<AnomalyAlertResponse> =
        anomalyAlertService.resolveAlert(alertId, userId, request).toApiResponse()
}
