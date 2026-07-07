package com.duit.goal

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import kotlinx.coroutines.flow.Flow
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/goals")
class GoalController(
    private val goalService: GoalService
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createGoal(
        @AuthenticationPrincipal userId: UUID,
        @RequestBody request: CreateGoalRequest
    ): ApiResponse<GoalResponse> =
        goalService.createGoal(userId, request).toResponse().toApiResponse()

    @GetMapping
    suspend fun getGoals(
        @AuthenticationPrincipal userId: UUID
    ): ApiResponse<Flow<GoalResponse>> =
        goalService.getGoals(userId).toApiResponse()

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteGoal(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ) = goalService.deleteGoal(userId, id)
}
