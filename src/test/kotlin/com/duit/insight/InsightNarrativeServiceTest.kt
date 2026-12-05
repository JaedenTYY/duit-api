package com.duit.insight

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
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
    fun `rejects an invalid provider response without a fabricated narrative`() {
        every { aiService.selectedProvider() } returns provider
        every { provider.name } returns "test"
        every { promptBuilder.build(any()) } returns "structured prompt"
        every { provider.generate(any()) } returns Mono.just("not-json")

        StepVerifier.create(service.generate(snapshot()))
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.INVALID_RESPONSE }
            .verify()
    }

    @Test
    fun `propagates a sanitized provider outage without a fabricated narrative`() {
        every { aiService.selectedProvider() } returns provider
        every { provider.name } returns "test"
        every { promptBuilder.build(any()) } returns "structured prompt"
        every { provider.generate(any()) } returns Mono.error(ProviderFailure(ProviderFailureReason.UNAVAILABLE))

        StepVerifier.create(service.generate(snapshot()))
            .expectError(ProviderFailure::class.java)
            .verify()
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
