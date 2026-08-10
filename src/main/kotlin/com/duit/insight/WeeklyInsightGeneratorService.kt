package com.duit.insight

import com.duit.financial.ReportingPeriodPolicy
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Clock
import java.util.Optional
import java.util.UUID

@Service
class WeeklyInsightGeneratorService(
    private val aggregationRepository: TransactionInsightAggregationRepository,
    private val insightRepository: InsightRepository,
    private val narrativeService: InsightNarrativeService,
    private val contentFactory: WeeklyInsightContentFactory,
    private val clock: Clock,
    private val reportingPeriodPolicy: ReportingPeriodPolicy
) {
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
        val period = reportingPeriodPolicy.currentWeek(clock)

        val core = Mono.zip(
            aggregationRepository.total(userId, period.current.from, period.current.to),
            aggregationRepository.total(userId, period.previous.from, period.previous.to),
            aggregationRepository.categoryTotals(userId, period.current.from, period.current.to).collectList(),
            aggregationRepository.categoryTotals(userId, period.previous.from, period.previous.to).collectList(),
            aggregationRepository.merchantTotals(userId, period.current.from, period.current.to).collectList()
        )
        val detail = Mono.zip(
            aggregationRepository.largestTransactions(userId, period.current.from, period.current.to).collectList(),
            aggregationRepository.billSettlementAggregate(userId, period.current.from, period.current.to)
                .map { Optional.of(it) }
                .defaultIfEmpty(Optional.empty())
        )

        return Mono.zip(core, detail).map { result ->
            val totals = result.t1
            val details = result.t2
            WeeklySpendingSnapshot(
                periodStart = period.periodStart,
                periodEnd = period.periodEnd,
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
