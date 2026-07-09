package com.duit.insight

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.time.LocalDate

class InsightNarrativeServiceTest {
    private val aiService = mockk<WeeklyInsightAiService>()
    private val promptBuilder = mockk<WeeklyInsightPromptBuilder>()
    private val provider = mockk<WeeklyInsightAiProvider>()
    private val service = InsightNarrativeService(
        aiService,
        promptBuilder,
        jacksonObjectMapper().findAndRegisterModules()
    )

    @Test
    fun `uses rule based fallback when provider returns invalid JSON`() {
        every { aiService.selectedProvider() } returns provider
        every { provider.name } returns "test"
        every { promptBuilder.build(any()) } returns "structured prompt"
        every { provider.generate(any()) } returns Mono.just("not-json")

        StepVerifier.create(service.generate(snapshot()))
            .assertNext {
                assertEquals("Your spending increased this week", it.headline)
                assertEquals(RiskLevel.HIGH, it.riskLevel)
                assertEquals(1, it.recommendations.size)
            }
            .verifyComplete()
    }

    @Test
    fun `uses rule based fallback when provider call fails`() {
        every { aiService.selectedProvider() } returns provider
        every { provider.name } returns "test"
        every { promptBuilder.build(any()) } returns "structured prompt"
        every { provider.generate(any()) } returns Mono.error(IllegalStateException("upstream unavailable"))

        StepVerifier.create(service.generate(snapshot()))
            .expectNextMatches { it.summary.contains("RM 120.00") }
            .verifyComplete()
    }

    private fun snapshot() = WeeklySpendingSnapshot(
        periodStart = LocalDate.parse("2026-07-03"),
        periodEnd = LocalDate.parse("2026-07-09"),
        current = PeriodTotal(BigDecimal("120.0000"), 4),
        previous = PeriodTotal(BigDecimal("80.0000"), 3),
        currentCategories = listOf(CategoryTotal("Food & Dining", BigDecimal("70.0000"))),
        previousCategories = listOf(CategoryTotal("Food & Dining", BigDecimal("40.0000"))),
        topMerchants = emptyList(),
        largestTransactions = emptyList(),
        billSettlements = null
    )
}
