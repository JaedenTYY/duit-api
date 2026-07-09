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
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/anomalies")
class AnomalyController(
    private val anomalyDetectionService: AnomalyDetectionService
) {
    @GetMapping
    fun list(@AuthenticationPrincipal userId: UUID): Mono<ApiResponse<List<AnomalyAlertResponse>>> =
        anomalyDetectionService.list(userId)
            .collectList()
            .map { it.toApiResponse() }

    @GetMapping("/latest")
    fun latest(@AuthenticationPrincipal userId: UUID): Mono<ApiResponse<AnomalyAlertResponse>> =
        anomalyDetectionService.latest(userId)
            .map { it.toApiResponse() }

    @PostMapping("/{id}/resolve")
    fun resolve(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @RequestBody request: ResolveAnomalyRequest
    ): Mono<ApiResponse<AnomalyAlertResponse>> =
        anomalyDetectionService.resolve(userId, id, request)
            .map { it.toApiResponse() }

    @PatchMapping("/{id}/resolve")
    fun resolveWithPatch(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @RequestBody request: ResolveAnomalyRequest
    ): Mono<ApiResponse<AnomalyAlertResponse>> =
        anomalyDetectionService.resolve(userId, id, request)
            .map { it.toApiResponse() }
}
