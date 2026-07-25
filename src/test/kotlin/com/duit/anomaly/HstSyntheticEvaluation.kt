package com.duit.anomaly

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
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
    require(args.size == 1) { "Expected the evaluation report output path" }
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

    val output = Path.of(args.single())
    Files.createDirectories(output.parent)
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
