package com.duit.anomaly

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import jakarta.validation.Valid
import java.util.UUID

@RestController
@RequestMapping("/anomalies")
class AnomalyController(
    private val anomalyDetectionService: AnomalyDetectionService,
    private val evidence: AnomalyEvidenceService
) {
    @GetMapping
    suspend fun list(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<AnomalyAlertResponse>> =
        evidence.withEvidence(userId, anomalyDetectionService.list(userId)).toApiResponse(exchange)

    @GetMapping("/latest")
    suspend fun latest(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<AnomalyAlertResponse> =
        evidence.withEvidence(userId, listOf(anomalyDetectionService.latest(userId))).single().toApiResponse(exchange)

    @PostMapping("/{id}/resolve")
    suspend fun resolve(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: ResolveAnomalyRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AnomalyAlertResponse> =
        anomalyDetectionService.resolve(userId, id, request).toApiResponse(exchange)

    @PatchMapping("/{id}/resolve")
    suspend fun resolveWithPatch(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: ResolveAnomalyRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AnomalyAlertResponse> =
        anomalyDetectionService.resolve(userId, id, request).toApiResponse(exchange)
}
