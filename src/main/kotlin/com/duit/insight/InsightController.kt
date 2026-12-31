package com.duit.insight

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.beans.factory.annotation.Value
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes

@RestController
@RequestMapping("/insights")
class InsightController(
    private val weeklyInsightGeneratorService: WeeklyInsightGeneratorService,
    private val schedules: WeeklyInsightScheduleRepository,
    private val rateLimitCoordinator: RateLimitCoordinator,
    @param:Value("\${insight.weekly-schedule-enabled:false}") private val schedulerAvailable: Boolean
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

    @GetMapping("/{id}/week")
    fun week(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<InsightWeekResponse>> =
        weeklyInsightGeneratorService.week(userId, id)
            .map { it.toApiResponse(exchange) }

    @GetMapping("/schedule")
    fun getSchedule(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<InsightScheduleStatus>> =
        schedules.get(userId).map { InsightScheduleStatus(it.enabled, it.timeZone, schedulerAvailable).toApiResponse(exchange) }

    @PutMapping("/schedule")
    fun saveSchedule(
        @AuthenticationPrincipal userId: UUID,
        @RequestBody preference: InsightSchedulePreference,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<InsightScheduleStatus>> =
        schedules.save(userId, preference).map { InsightScheduleStatus(it.enabled, it.timeZone, schedulerAvailable).toApiResponse(exchange) }

    @PostMapping("/generate")
    fun generate(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<Insight>> =
        rateLimitCoordinator.protect(
            RateLimitPolicyNames.INSIGHT_GENERATION,
            RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        ) {
            weeklyInsightGeneratorService.generate(userId)
        }
            .map { it.toApiResponse(exchange) }
}
