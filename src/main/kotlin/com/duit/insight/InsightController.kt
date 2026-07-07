package com.duit.insight

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import java.time.LocalDate
import java.time.Instant

data class InsightDto(
    val id: UUID?,
    val userId: UUID,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val content: JsonNode,
    val generatedAt: Instant?
)

fun Insight.toDto(objectMapper: ObjectMapper) = InsightDto(
    id = id,
    userId = userId,
    periodStart = periodStart,
    periodEnd = periodEnd,
    content = objectMapper.readTree(content.asString()),
    generatedAt = generatedAt
)

@RestController
@RequestMapping("/insights")
class InsightController(
    private val insightService: InsightService,
    private val objectMapper: ObjectMapper
) {

    @GetMapping
    suspend fun getInsights(
        @AuthenticationPrincipal userId: UUID
    ): ApiResponse<List<InsightDto>> =
        insightService.getUserInsights(userId).map { it.toDto(objectMapper) }.toList().toApiResponse()
}
