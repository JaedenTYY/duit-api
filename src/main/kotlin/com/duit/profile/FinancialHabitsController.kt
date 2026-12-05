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
import java.util.UUID

// No service layer: there is no domain logic beyond an owner-scoped read and upsert.
@RestController
@RequestMapping("/financial-habits")
class FinancialHabitsController(
    private val repository: FinancialHabitsRepository
) {
    @GetMapping
    suspend fun getFinancialHabits(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<FinancialHabitsStateResponse> =
        FinancialHabitsStateResponse(repository.findByUserId(userId)).toApiResponse(exchange)

    @PutMapping
    suspend fun saveFinancialHabits(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: SaveFinancialHabitsRequest,
        exchange: ServerWebExchange
    ): ApiResponse<FinancialHabitsResponse> =
        repository.upsert(userId, request).toApiResponse(exchange)
}
