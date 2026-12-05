package com.duit.profile

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/financial-habits")
class FinancialHabitsController(
    private val service: FinancialHabitsService
) {
    @GetMapping
    fun getFinancialHabits(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<FinancialHabitsStateResponse>> =
        service.get(userId)
            .map { it.toApiResponse(exchange) }

    @PutMapping
    fun saveFinancialHabits(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: SaveFinancialHabitsRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<FinancialHabitsResponse>> =
        service.save(userId, request)
            .map { it.toApiResponse(exchange) }
}
