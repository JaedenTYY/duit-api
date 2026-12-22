package com.duit.ratelimit

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

data class UsageResponse(
    @field:Schema(allowableValues = ["receipt", "statement", "insight"])
    val feature: String,
    val dayLimit: Long,
    val dayLeft: Long,
    val dayResetsAt: Instant,
    @field:Schema(description = "Set only while the hourly limit is used up: when the next one is allowed.")
    val nextAt: Instant?
)

@RestController
class UsageController(private val coordinator: RateLimitCoordinator) {
    @GetMapping("/usage")
    @Operation(operationId = "getUsage", summary = "How many AI and OCR uses the user has left", description = "Reading this uses none of them.")
    fun usage(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<List<UsageResponse>>> {
        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        return Flux.fromIterable(FEATURES)
            .concatMap { (feature, policy) ->
                coordinator.allowance(policy, subject)
                    .map { UsageResponse(feature, it.dayLimit, it.dayLeft, it.dayResetsAt, it.nextAt) }
            }
            .collectList()
            .map { it.toApiResponse(exchange) }
    }

    private companion object {
        val FEATURES = listOf(
            "receipt" to RateLimitPolicyNames.RECEIPT_PROCESSING,
            "statement" to RateLimitPolicyNames.STATEMENT_PROCESSING,
            "insight" to RateLimitPolicyNames.INSIGHT_GENERATION
        )
    }
}
