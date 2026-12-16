package com.duit.anomaly

import com.duit.transaction.Transaction
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.system.measureNanoTime

private data class SyntheticObservation(
    val features: HstFeatureVector,
    val anomalous: Boolean
)

private data class EvaluationMetrics(
    var truePositives: Int = 0,
    var falsePositives: Int = 0,
    var trueNegatives: Int = 0,
    var falseNegatives: Int = 0
) {
    fun record(expected: Boolean, predicted: Boolean) {
        when {
            expected && predicted -> truePositives++
            !expected && predicted -> falsePositives++
            !expected -> trueNegatives++
            else -> falseNegatives++
        }
    }

    val precision: Double
        get() = ratio(truePositives, truePositives + falsePositives)
    val recall: Double
        get() = ratio(truePositives, truePositives + falseNegatives)
    val f1: Double
        get() = if (precision + recall == 0.0) 0.0 else 2.0 * precision * recall / (precision + recall)
    val falsePositiveRate: Double
        get() = ratio(falsePositives, falsePositives + trueNegatives)

    private fun ratio(numerator: Int, denominator: Int): Double =
        if (denominator == 0) 0.0 else numerator.toDouble() / denominator
}

private class OnlineZScore {
    private var count = 0L
    private var mean = 0.0
    private var m2 = 0.0

    fun scoreBeforeUpdate(value: Double): Double {
        if (count < 2) return 0.0
        val standardDeviation = sqrt((m2 / (count - 1)).coerceAtLeast(0.0))
        return if (standardDeviation < 1e-9) {
            if (value == mean) 0.0 else Double.POSITIVE_INFINITY
        } else {
            kotlin.math.abs(value - mean) / standardDeviation
        }
    }

    fun update(value: Double) {
        count++
        val delta = value - mean
        mean += delta / count
        m2 += delta * (value - mean)
    }
}

fun main(args: Array<String>) {
    require(args.size == 1 || args.size == 2 && args[1] == "temporal-v1") {
        "Expected the report output path and optional temporal-v1 mode"
    }
    if (args.size == 2) {
        writeReport(Path.of(args[0]), temporalEvaluation())
        return
    }
    val configuration = HalfSpaceTreeConfiguration(
        treeCount = 15,
        maxDepth = 12,
        windowSize = 100,
        sizeLimit = 10,
        randomSeed = 1_904_202_011L,
        featureCount = HstFeatureProjector.FEATURE_NAMES.size
    )
    val threshold = 0.95
    val stream = syntheticStream(seed = 2_011, size = 1_000)
    val algorithm = StreamingHalfSpaceTrees(configuration)
    val zScore = OnlineZScore()
    var state = algorithm.initialState()
    val hstMetrics = EvaluationMetrics()
    val zMetrics = EvaluationMetrics()
    var coldStartCount = 0
    var processingNanos = 0L

    stream.forEach { observation ->
        val amountFeature = observation.features.values[0]
        val zBeforeUpdate = zScore.scoreBeforeUpdate(amountFeature)
        lateinit var result: HalfSpaceTreeObservation
        processingNanos += measureNanoTime {
            result = algorithm.observe(state, observation.features)
        }
        state = result.state
        if (result.coldStart) {
            coldStartCount++
        } else {
            hstMetrics.record(observation.anomalous, result.normalizedAnomalyScore >= threshold)
            zMetrics.record(observation.anomalous, zBeforeUpdate >= 3.0)
        }
        zScore.update(amountFeature)
    }

    val stateBytes = jacksonObjectMapper()
        .findAndRegisterModules()
        .writeValueAsBytes(state)
        .size
    val averageMicros = processingNanos.toDouble() / stream.size / 1_000.0
    val report = buildString {
        appendLine("Streaming Half-Space Trees deterministic engineering evaluation")
        appendLine("This synthetic harness is not final academic or real-world validation.")
        appendLine("Seed: 2011")
        appendLine("Observations: ${stream.size}")
        appendLine("Cold-start observations: $coldStartCount")
        appendLine()
        appendMetrics("Streaming Half-Space Trees", hstMetrics)
        appendLine()
        appendMetrics("Online amount Z-score baseline", zMetrics)
        appendLine()
        appendLine("Average HST processing time: ${"%.3f".format(java.util.Locale.ROOT, averageMicros)} microseconds")
        appendLine("Approximate serialized HST state size: $stateBytes bytes")
        appendLine(
            "Configuration: trees=${configuration.treeCount}, depth=${configuration.maxDepth}, " +
                "window=${configuration.windowSize}, sizeLimit=${configuration.sizeLimit}, threshold=$threshold"
        )
    }

    writeReport(Path.of(args.single()), report)
}

private fun writeReport(output: Path, report: String) {
    Files.createDirectories(output.toAbsolutePath().parent)
    Files.writeString(
        output,
        report,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE
    )
    print(report)
}

private fun StringBuilder.appendMetrics(name: String, metrics: EvaluationMetrics) {
    appendLine(name)
    appendLine("  True positives: ${metrics.truePositives}")
    appendLine("  False positives: ${metrics.falsePositives}")
    appendLine("  True negatives: ${metrics.trueNegatives}")
    appendLine("  False negatives: ${metrics.falseNegatives}")
    appendLine("  Precision: ${format(metrics.precision)}")
    appendLine("  Recall: ${format(metrics.recall)}")
    appendLine("  F1: ${format(metrics.f1)}")
    appendLine("  False-positive rate: ${format(metrics.falsePositiveRate)}")
}

private fun format(value: Double): String = "%.4f".format(java.util.Locale.ROOT, value)

private fun syntheticStream(seed: Int, size: Int): List<SyntheticObservation> {
    val random = Random(seed)
    return List(size) { index ->
        val amountSpike = index >= 100 && index % 41 == 0
        val newMerchant = index >= 100 && index % 53 == 0
        val unusualTime = index >= 100 && index % 67 == 0
        val velocityBurst = index in 300..307 || index in 650..658
        val drift = index in 800..849
        val anomalous = amountSpike || newMerchant || unusualTime || velocityBurst || drift
        val jitter = random.nextDouble(-0.015, 0.015)
        val driftLevel = (if (drift) 0.65 + (index - 800) / 100.0 else 0.04)
            .coerceIn(0.0, 1.0)

        SyntheticObservation(
            features = HstFeatureVector(
                listOf(
                    if (amountSpike) 0.95 else (0.34 + jitter).coerceIn(0.0, 1.0),
                    if (amountSpike) 1.0 else if (drift) driftLevel else 0.05,
                    if (newMerchant) 1.0 else 0.04,
                    if (newMerchant) 0.85 else 0.03,
                    if (unusualTime) 0.02 else 0.50 + jitter,
                    if (unusualTime) 0.03 else 0.99 - kotlin.math.abs(jitter),
                    0.50 + jitter,
                    0.99 - kotlin.math.abs(jitter),
                    if (unusualTime) 1.0 else 0.03,
                    if (velocityBurst) 1.0 else 0.05,
                    driftLevel.coerceIn(0.0, 1.0)
                )
            ),
            anomalous = anomalous
        )
    }
}

private data class TemporalExpense(val transaction: Transaction, val scenario: String) {
    val anomalous: Boolean get() = scenario != "ordinary"
}

private fun temporalEvaluation(): String {
    val properties = AnomalyProperties()
    val scorer = HstAnomalyScorer(properties)
    val projector = HstFeatureProjector(properties)
    val extractor = TransactionFeatureExtractor(properties.zoneId)
    val updater = OnlineAnomalyModelUpdater(properties.zoneId)
    val context = TransactionContext("Synthetic merchant", "Synthetic category")
    val seed = 54_243
    val cutoffs = listOf("HST deployed 0.95", "HST prior-study 0.65", "Online amount Z 3.0")
    val totals = cutoffs.associateWith { EvaluationMetrics() }
    val perScenario = cutoffs.associateWith { linkedMapOf<String, EvaluationMetrics>() }
    var coldCount = 0
    var coldMisses = 0
    var elapsed = 0L
    var eventCount = 0
    return buildString {
        appendLine("Chronological synthetic SEA replay temporal-v1, seed $seed, 12 independent users")
        appendLine("Thresholds fixed before replay; no tuning on this data. No live data or I/O timing.")
        for (userIndex in 0 until 12) {
            val timeline = temporalExpenses(seed + userIndex, userIndex)
            val individual = cutoffs.associateWith { EvaluationMetrics() }
            val z = OnlineZScore()
            var model = OnlineAnomalyModel()
            var state = scorer.initialState()
            var userCold = 0
            timeline.forEach { event ->
                val transaction = event.transaction
                val zBeforeUpdate = z.scoreBeforeUpdate(transaction.amountMyr.toDouble())
                lateinit var result: HstScoringOutcome
                elapsed += measureNanoTime {
                    val features = extractor.extract(transaction, context, model)
                    result = scorer.observe(projector.project(transaction, features), features, state)
                    model = updater.update(model, transaction)
                }
                state = result.state
                if (result.scoring.coldStart) {
                    userCold++
                    if (event.anomalous) coldMisses++
                }
                val outcomes = listOf(
                    result.scoring.isAnomaly,
                    !result.scoring.coldStart && result.scoring.score >= BigDecimal("0.65"),
                    !result.scoring.coldStart && zBeforeUpdate >= 3.0
                )
                cutoffs.zip(outcomes).forEach { (name, predicted) ->
                    totals.getValue(name).record(event.anomalous, predicted)
                    individual.getValue(name).record(event.anomalous, predicted)
                    val phase = if (result.scoring.coldStart) "cold" else "warm"
                    perScenario.getValue(name).getOrPut("$phase/${event.scenario}") {
                        EvaluationMetrics()
                    }.record(event.anomalous, predicted)
                }
                z.update(transaction.amountMyr.toDouble())
            }
            check(model.observationCount == timeline.size.toLong() && state.samplesSeen == model.observationCount)
            eventCount += timeline.size
            coldCount += userCold
            appendLine("User $userIndex – ${timeline.size} expenses, $userCold cold")
            individual.forEach { (name, metrics) -> appendMetrics(name, metrics) }
        }
        appendLine("Total observations: $eventCount; cold: $coldCount; injected during cold start: $coldMisses")
        appendLine("Average feature extraction + HST + state update: ${format(elapsed / eventCount / 1_000.0)} µs")
        totals.forEach { (name, metrics) ->
            appendMetrics(name, metrics)
            perScenario.getValue(name).forEach { (scenario, results) -> appendMetrics("  $scenario", results) }
        }
    }
}

private fun temporalExpenses(seed: Int, userIndex: Int): List<TemporalExpense> {
    val random = Random(seed)
    val start = LocalDate.of(2025, 1, 1)
    val zone = ZoneId.of("Asia/Kuala_Lumpur")
    val userId = UUID(0L, userIndex.toLong() + 1)
    val spendingScale = 0.6 + 0.17 * userIndex
    val expenses = mutableListOf<TemporalExpense>()

    fun add(day: Int, hour: Int, category: Int, merchant: Int, median: Double, scenario: String = "ordinary") {
        val jitter = exp(random.nextDouble(-0.5, 0.5) + if (random.nextInt(20) == 0) 0.8 else 0.0)
        val amount = BigDecimal.valueOf(median * spendingScale * jitter).setScale(2, RoundingMode.HALF_UP)
        val occurredAt = start.plusDays(day.toLong()).atTime(hour, random.nextInt(60)).atZone(zone).toInstant()
        expenses += TemporalExpense(
            Transaction(
                userId = userId,
                amount = amount,
                currency = "MYR",
                amountMyr = amount,
                fxRate = BigDecimal.ONE,
                merchantId = UUID(1L, merchant.toLong()),
                categoryId = UUID(2L, category.toLong()),
                description = null,
                occurredAt = occurredAt,
                createdAt = occurredAt
            ),
            scenario
        )
    }

    for (day in 0 until 210) {
        val date = start.plusDays(day.toLong())
        val weekend = date.dayOfWeek.value >= 6
        if (random.nextInt(10) < 7) add(day, 12 + random.nextInt(3), 1, random.nextInt(1, 5), 12.0)
        if (!weekend && random.nextInt(10) < 7) add(day, 7 + random.nextInt(2), 2, 5 + userIndex % 3, 8.0)
        if (weekend && random.nextBoolean()) add(day, 17, 3, 9 + userIndex % 3, 48.0)
        if (date.dayOfMonth == 25) add(day, 19, 3, 14, 120.0)
        if (date.dayOfMonth == 3) add(day, 20, 4, 15, 70.0)

        when (day) {
            8, 108 + userIndex -> add(day, 13, 1, 1, 650.0, "large-amount")
            130 + userIndex -> add(day, 3, 1, 2, 12.0, "unusual-time")
            145 + userIndex -> add(day, 18, 5, 19, 36.0, "new-category")
        }
        if (day in 153..202 && day % 7 == userIndex % 7) {
            add(day, 14, 1, 3, 13.0 * (1.0 + (day - 153) * 0.03), "gradual-drift")
        }
    }
    return expenses.sortedBy { it.transaction.occurredAt }
}
