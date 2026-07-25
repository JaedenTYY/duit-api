package com.duit.anomaly

import jakarta.validation.Valid
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.time.ZoneId

@Validated
@ConfigurationProperties(prefix = "app.anomaly")
data class AnomalyProperties(
    @field:NotBlank
    val algorithm: String = "streaming-half-space-trees",
    @field:NotBlank
    val zoneId: String = "Asia/Kuala_Lumpur",
    @field:Valid
    val hst: HstProperties = HstProperties()
) {
    val normalizedZoneId: String
        get() = ZoneId.of(zoneId).id

    init {
        require(algorithm == "streaming-half-space-trees") {
            "app.anomaly.algorithm must be streaming-half-space-trees"
        }
        ZoneId.of(zoneId)
    }
}

data class HstProperties(
    @field:Min(1)
    @field:Max(100)
    val treeCount: Int = 15,
    @field:Min(1)
    @field:Max(30)
    val maxDepth: Int = 12,
    @field:Min(2)
    @field:Max(10_000)
    val windowSize: Int = 100,
    @field:Min(0)
    val sizeLimit: Int = 10,
    @field:DecimalMin("0.0")
    @field:DecimalMax("1.0")
    val threshold: Double = 0.95,
    val randomSeed: Long = 1_904_202_011L,
    @field:Positive
    val amountReferenceMyr: Double = 10_000.0,
    @field:Min(2)
    val bootstrapLimit: Int = 500
) {
    @get:AssertTrue(message = "app.anomaly.hst.size-limit must be less than window-size")
    val validSizeLimit: Boolean
        get() = sizeLimit < windowSize

    @get:AssertTrue(message = "app.anomaly.hst.bootstrap-limit must be at least window-size")
    val validBootstrapLimit: Boolean
        get() = bootstrapLimit >= windowSize

    @get:AssertTrue(message = "app.anomaly.hst tree-count × window-size × (max-depth + 1) exceeds 250000")
    val validSparseStateBudget: Boolean
        get() = sparseStateBudget(treeCount, maxDepth, windowSize) <= MAX_VISITED_NODES_PER_WINDOW

    init {
        require(treeCount in 1..100) { "treeCount must be between 1 and 100" }
        require(maxDepth in 1..30) { "maxDepth must be between 1 and 30" }
        require(windowSize in 2..10_000) { "windowSize must be between 2 and 10000" }
        require(sizeLimit in 0 until windowSize) {
            "sizeLimit must be greater than or equal to 0 and less than windowSize"
        }
        require(threshold in 0.0..1.0) { "threshold must be between 0 and 1" }
        require(amountReferenceMyr > 0.0 && amountReferenceMyr.isFinite()) {
            "amountReferenceMyr must be finite and positive"
        }
        require(bootstrapLimit >= windowSize) {
            "bootstrapLimit must be at least windowSize"
        }
        require(sparseStateBudget(treeCount, maxDepth, windowSize) <= MAX_VISITED_NODES_PER_WINDOW) {
            "treeCount × windowSize × (maxDepth + 1) must not exceed $MAX_VISITED_NODES_PER_WINDOW"
        }
    }

    fun algorithmConfiguration(featureCount: Int): HalfSpaceTreeConfiguration =
        HalfSpaceTreeConfiguration(
            treeCount = treeCount,
            maxDepth = maxDepth,
            windowSize = windowSize,
            sizeLimit = sizeLimit,
            randomSeed = randomSeed,
            featureCount = featureCount
        )

    companion object {
        const val MAX_VISITED_NODES_PER_WINDOW = 250_000L

        fun sparseStateBudget(treeCount: Int, maxDepth: Int, windowSize: Int): Long =
            treeCount.toLong() * windowSize.toLong() * (maxDepth + 1L)
    }
}

data class HalfSpaceTreeConfiguration(
    val treeCount: Int,
    val maxDepth: Int,
    val windowSize: Int,
    val sizeLimit: Int,
    val randomSeed: Long,
    val featureCount: Int
) {
    init {
        require(treeCount in 1..100) { "treeCount must be between 1 and 100" }
        require(maxDepth in 1..30) { "maxDepth must be between 1 and 30" }
        require(windowSize in 2..10_000) { "windowSize must be between 2 and 10000" }
        require(sizeLimit in 0 until windowSize) {
            "sizeLimit must be greater than or equal to 0 and less than windowSize"
        }
        require(featureCount > 0) { "featureCount must be positive" }
        require(
            HstProperties.sparseStateBudget(treeCount, maxDepth, windowSize) <=
                HstProperties.MAX_VISITED_NODES_PER_WINDOW
        ) {
            "treeCount × windowSize × (maxDepth + 1) exceeds the sparse state budget"
        }
    }
}
