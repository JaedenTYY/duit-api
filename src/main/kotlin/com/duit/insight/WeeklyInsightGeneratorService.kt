package com.duit.insight

import com.duit.financial.ReportingPeriodPolicy
import com.duit.financial.WeeklyReportingPeriod
import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.privacy.DeletionGuard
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
    private val reportingPeriodPolicy: ReportingPeriodPolicy,
    private val deletionGuard: DeletionGuard,
    private val consents: ConsentService
) {
    fun generate(userId: UUID): Mono<Insight> =
        aggregate(userId)
            .flatMap { snapshot -> generateFromSnapshot(userId, snapshot) }

    fun generateCompletedWeek(userId: UUID, period: WeeklyReportingPeriod): Mono<Insight> =
        aggregate(userId, period)
            .filter { it.current.transactionCount > 0 }
            .flatMap { snapshot -> generateFromSnapshot(userId, snapshot) }

    private fun generateFromSnapshot(userId: UUID, snapshot: WeeklySpendingSnapshot): Mono<Insight> =
        deletionGuard.ensureActive(userId)
            .then(consents.require(userId, ConsentPurpose.weekly_insight))
            .then(narrativeService.generate(snapshot))
            .map { narrative -> contentFactory.create(snapshot, narrative) }
            .flatMap { content ->
                deletionGuard.ensureActive(userId).then(
                    insightRepository.save(
                        userId = userId,
                        periodStart = snapshot.periodStart,
                        periodEnd = snapshot.periodEnd,
                        content = content
                    )
                )
            }

    fun latest(userId: UUID): Mono<Insight> =
        insightRepository.findLatestByUserId(userId)
            .switchIfEmpty(Mono.error(InsightNotFoundException("No weekly insight has been generated yet")))

    fun list(userId: UUID): Flux<Insight> = insightRepository.findByUserId(userId)

    // shortcut: weeks are cut at Malaysian midnight, store the zone with the insight once scheduled reviews run elsewhere.
    fun week(userId: UUID, id: UUID): Mono<InsightWeekResponse> =
        insightRepository.findByIdAndUserId(id, userId)
            .switchIfEmpty(Mono.error(InsightNotFoundException("Insight not found")))
            .flatMap { insight ->
                val period = reportingPeriodPolicy.weekEnding(insight.periodEnd)
                Mono.zip(
                    aggregationRepository.expenses(userId, period.current.from, period.current.to).collectList(),
                    aggregationRepository.categoryTotals(userId, period.previous.from, period.previous.to).collectList()
                ).map { result ->
                    InsightWeekResponse(
                        periodStart = insight.periodStart,
                        periodEnd = insight.periodEnd,
                        expenses = result.t1,
                        previousCategories = result.t2.map { InsightWeekCategory(it.categoryName, it.amount.toPlainString()) }
                    )
                }
            }

    internal fun aggregate(userId: UUID): Mono<WeeklySpendingSnapshot> =
        aggregate(userId, reportingPeriodPolicy.currentWeek(clock))

    private fun aggregate(userId: UUID, period: WeeklyReportingPeriod): Mono<WeeklySpendingSnapshot> {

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
