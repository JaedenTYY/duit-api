package com.duit.insight

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.Optional
import java.util.UUID

@Service
class WeeklyInsightGeneratorService(
    private val aggregationRepository: TransactionInsightAggregationRepository,
    private val insightRepository: InsightRepository,
    private val narrativeService: InsightNarrativeService,
    private val contentFactory: WeeklyInsightContentFactory,
    private val clock: Clock,
    @Value("\${app.insights.zone-id:Asia/Kuala_Lumpur}") zoneId: String
) {
    private val insightZone = ZoneId.of(zoneId)

    fun generate(userId: UUID): Mono<Insight> =
        aggregate(userId)
            .flatMap { snapshot ->
                narrativeService.generate(snapshot)
                    .map { narrative -> snapshot to contentFactory.create(snapshot, narrative) }
            }
            .flatMap { (snapshot, content) ->
                insightRepository.save(
                    userId = userId,
                    periodStart = snapshot.periodStart,
                    periodEnd = snapshot.periodEnd,
                    content = content
                )
            }

    fun latest(userId: UUID): Mono<Insight> =
        insightRepository.findLatestByUserId(userId)
            .switchIfEmpty(Mono.error(InsightNotFoundException("No weekly insight has been generated yet")))

    fun list(userId: UUID): Flux<Insight> = insightRepository.findByUserId(userId)

    internal fun aggregate(userId: UUID): Mono<WeeklySpendingSnapshot> {
        val periodEnd = LocalDate.now(clock.withZone(insightZone))
        val periodStart = periodEnd.minusDays(6)
        val currentFrom = periodStart.atStartOfDay(insightZone).toInstant()
        val currentTo = periodEnd.plusDays(1).atStartOfDay(insightZone).toInstant()
        val previousFrom = periodStart.minusDays(7).atStartOfDay(insightZone).toInstant()
        val previousTo = currentFrom

        val core = Mono.zip(
            aggregationRepository.total(userId, currentFrom, currentTo),
            aggregationRepository.total(userId, previousFrom, previousTo),
            aggregationRepository.categoryTotals(userId, currentFrom, currentTo).collectList(),
            aggregationRepository.categoryTotals(userId, previousFrom, previousTo).collectList(),
            aggregationRepository.merchantTotals(userId, currentFrom, currentTo).collectList()
        )
        val detail = Mono.zip(
            aggregationRepository.largestTransactions(userId, currentFrom, currentTo).collectList(),
            aggregationRepository.billSettlementAggregate(userId, currentFrom, currentTo)
                .map { Optional.of(it) }
                .defaultIfEmpty(Optional.empty())
        )

        return Mono.zip(core, detail).map { result ->
            val totals = result.t1
            val details = result.t2
            WeeklySpendingSnapshot(
                periodStart = periodStart,
                periodEnd = periodEnd,
                current = totals.t1,
                previous = totals.t2,
                currentCategories = totals.t3,
                previousCategories = totals.t4,
                topMerchants = totals.t5,
                largestTransactions = details.t1,
                billSettlements = details.t2.orElse(null)
            )
        }
    }
}

class InsightNotFoundException(message: String) : RuntimeException(message)
