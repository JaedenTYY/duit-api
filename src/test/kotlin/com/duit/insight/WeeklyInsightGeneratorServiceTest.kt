package com.duit.insight

import com.duit.privacy.grantedConsents
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class WeeklyInsightGeneratorServiceTest {
    @Test
    fun `aggregates current and previous seven day windows`() {
        val repository = mockk<TransactionInsightAggregationRepository>()
        every { repository.total(any(), any(), any()) } returnsMany listOf(
            Mono.just(PeriodTotal(BigDecimal("150.0000"), 5)),
            Mono.just(PeriodTotal(BigDecimal("100.0000"), 4))
        )
        every { repository.categoryTotals(any(), any(), any()) } returnsMany listOf(
            Flux.just(CategoryTotal("Food & Dining", BigDecimal("90.0000"))),
            Flux.just(CategoryTotal("Food & Dining", BigDecimal("60.0000")))
        )
        every { repository.merchantTotals(any(), any(), any()) } returns
            Flux.just(MerchantTotal("ZUS Coffee", BigDecimal("25.0000")))
        every { repository.largestTransactions(any(), any(), any()) } returns Flux.empty()
        every { repository.billSettlementAggregate(any(), any(), any()) } returns Mono.empty()

        val service = WeeklyInsightGeneratorService(
            aggregationRepository = repository,
            insightRepository = mockk(),
            narrativeService = mockk(),
            contentFactory = mockk(),
            clock = Clock.fixed(Instant.parse("2026-07-09T04:00:00Z"), ZoneOffset.UTC),
            reportingPeriodPolicy = com.duit.financial.ReportingPeriodPolicy(),
            deletionGuard = mockk(relaxed = true),
            consents = grantedConsents()
        )

        StepVerifier.create(service.aggregate(UUID.randomUUID()))
            .assertNext {
                assertEquals("2026-07-03", it.periodStart.toString())
                assertEquals("2026-07-09", it.periodEnd.toString())
                assertEquals(BigDecimal("150.0000"), it.current.total)
                assertEquals(BigDecimal("100.0000"), it.previous.total)
                assertEquals("ZUS Coffee", it.topMerchants.single().merchantName)
            }
            .verifyComplete()
    }
}
