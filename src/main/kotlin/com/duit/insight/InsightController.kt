package com.duit.insight

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/insights")
class InsightController(
    private val weeklyInsightGeneratorService: WeeklyInsightGeneratorService
) {
    @GetMapping
    fun list(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<List<Insight>>> =
        weeklyInsightGeneratorService.list(userId)
            .collectList()
            .map { it.toApiResponse(exchange) }

    @GetMapping("/latest")
    fun latest(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<Insight>> =
        weeklyInsightGeneratorService.latest(userId)
            .map { it.toApiResponse(exchange) }

    @PostMapping("/generate")
    fun generate(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<Insight>> =
        weeklyInsightGeneratorService.generate(userId)
            .map { it.toApiResponse(exchange) }
}
