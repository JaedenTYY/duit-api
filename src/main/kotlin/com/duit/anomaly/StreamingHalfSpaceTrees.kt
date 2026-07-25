package com.duit.anomaly

import kotlin.math.pow

data class HalfSpaceTreeObservation(
    val state: HalfSpaceTreeState,
    val rawMassDepthScore: Double?,
    val normalizedAnomalyScore: Double,
    val coldStart: Boolean,
    val traversalSteps: Int
)

/**
 * Pure implementation of Streaming Half-Space Trees from Tan, Ting and Liu (IJCAI 2011).
 *
 * The paper materializes complete random binary trees. Duit regenerates the same fixed,
 * data-independent split for a node from deterministic identifiers and persists only positive
 * masses. This changes representation, not the scoring or two-window update semantics.
 */
class StreamingHalfSpaceTrees(
    val configuration: HalfSpaceTreeConfiguration
) {
    fun initialState(): HalfSpaceTreeState = HalfSpaceTreeState(configuration)

    fun observe(
        state: HalfSpaceTreeState,
        vector: HstFeatureVector
    ): HalfSpaceTreeObservation {
        validate(state, vector)

        if (state.coldStart) {
            state.trees.forEachIndexed { treeIndex, masses ->
                incrementPath(masses.reference, traversalPath(treeIndex, vector))
            }
            val learnedState = state.copy(
                samplesSeen = state.samplesSeen + 1,
                referenceSamples = state.referenceSamples + 1
            )
            return HalfSpaceTreeObservation(
                state = learnedState,
                rawMassDepthScore = null,
                normalizedAnomalyScore = 0.0,
                coldStart = true,
                traversalSteps = configuration.treeCount * (configuration.maxDepth + 1)
            )
        }

        var rawScore = 0.0
        var scoreSteps = 0
        val paths = ArrayList<List<Long>>(configuration.treeCount)
        state.trees.forEachIndexed { treeIndex, masses ->
            val path = traversalPath(treeIndex, vector)
            paths += path
            val terminal = terminalNode(path, masses.reference)
            rawScore += (masses.reference[terminal.nodeId] ?: 0) * 2.0.pow(terminal.depth)
            scoreSteps += terminal.depth + 1
        }

        state.trees.forEachIndexed { treeIndex, masses ->
            incrementPath(masses.latest, paths[treeIndex])
        }
        val nextLatestSamples = state.latestSamples + 1
        val rotated = nextLatestSamples == configuration.windowSize
        val updatedState = if (rotated) {
            state.copy(
                samplesSeen = state.samplesSeen + 1,
                referenceSamples = configuration.windowSize,
                latestSamples = 0,
                windowsRotated = state.windowsRotated + 1,
                trees = state.trees.map { masses ->
                    HalfSpaceTreeMassState(reference = masses.latest)
                }
            )
        } else {
            state.copy(
                samplesSeen = state.samplesSeen + 1,
                latestSamples = nextLatestSamples
            )
        }

        val theoreticalMaximum =
            configuration.treeCount.toDouble() *
                configuration.windowSize.toDouble() *
                2.0.pow(configuration.maxDepth)
        val normalized = (1.0 - rawScore / theoreticalMaximum).coerceIn(0.0, 1.0)
        return HalfSpaceTreeObservation(
            state = updatedState,
            rawMassDepthScore = rawScore,
            normalizedAnomalyScore = normalized,
            coldStart = false,
            traversalSteps = scoreSteps + configuration.treeCount * (configuration.maxDepth + 1)
        )
    }

    internal fun traversalPath(treeIndex: Int, vector: HstFeatureVector): List<Long> {
        require(treeIndex in 0 until configuration.treeCount) { "Invalid tree index $treeIndex" }
        require(vector.values.size == configuration.featureCount) {
            "Expected ${configuration.featureCount} Half-Space Trees features, got ${vector.values.size}"
        }

        val minimums = DoubleArray(configuration.featureCount)
        val maximums = DoubleArray(configuration.featureCount)
        for (featureIndex in 0 until configuration.featureCount) {
            val centre = unitDouble(
                mixedSeed(
                    configuration.randomSeed,
                    treeIndex.toLong() + 1,
                    featureIndex.toLong() + 1,
                    WORKSPACE_SALT
                )
            )
            val radius = 2.0 * maxOf(centre, 1.0 - centre)
            minimums[featureIndex] = centre - radius
            maximums[featureIndex] = centre + radius
        }

        val path = ArrayList<Long>(configuration.maxDepth + 1)
        var nodeId = 1L
        for (depth in 0..configuration.maxDepth) {
            path += nodeId
            if (depth == configuration.maxDepth) break

            val splitFeature = splitFeature(treeIndex, nodeId)
            val midpoint = (minimums[splitFeature] + maximums[splitFeature]) / 2.0
            if (vector.values[splitFeature] <= midpoint) {
                maximums[splitFeature] = midpoint
                nodeId *= 2
            } else {
                minimums[splitFeature] = midpoint
                nodeId = nodeId * 2 + 1
            }
        }
        return path
    }

    private fun terminalNode(path: List<Long>, reference: Map<Long, Int>): TerminalNode {
        path.forEachIndexed { depth, nodeId ->
            val mass = reference[nodeId] ?: 0
            if (depth == configuration.maxDepth || mass <= configuration.sizeLimit) {
                return TerminalNode(nodeId, depth)
            }
        }
        error("A traversal path must contain a terminal node")
    }

    private fun splitFeature(treeIndex: Int, nodeId: Long): Int {
        val random = mixedSeed(
            configuration.randomSeed,
            treeIndex.toLong() + 1,
            nodeId,
            SPLIT_SALT
        )
        return ((random ushr 1) % configuration.featureCount.toLong()).toInt()
    }

    private fun incrementPath(masses: MutableMap<Long, Int>, path: List<Long>) {
        path.forEach { nodeId ->
            masses[nodeId] = (masses[nodeId] ?: 0) + 1
        }
    }

    private fun validate(state: HalfSpaceTreeState, vector: HstFeatureVector) {
        require(state.configuration == configuration) {
            "Half-Space Trees state configuration does not match the active configuration"
        }
        require(vector.values.size == configuration.featureCount) {
            "Expected ${configuration.featureCount} Half-Space Trees features, got ${vector.values.size}"
        }
    }

    private fun mixedSeed(seed: Long, first: Long, second: Long, salt: Long): Long {
        var value =
            seed xor salt xor (ALGORITHM_IMPLEMENTATION_VERSION.toLong() * VERSION_GAMMA)
        value = mix64(value xor first * GOLDEN_GAMMA)
        return mix64(value xor second * NODE_GAMMA)
    }

    private fun mix64(input: Long): Long {
        var value = input
        value = (value xor (value ushr 30)) * MIX_MULTIPLIER_ONE
        value = (value xor (value ushr 27)) * MIX_MULTIPLIER_TWO
        return value xor (value ushr 31)
    }

    private fun unitDouble(value: Long): Double =
        (value ushr 11).toDouble() * DOUBLE_UNIT

    private data class TerminalNode(val nodeId: Long, val depth: Int)

    companion object {
        const val ALGORITHM_IMPLEMENTATION_VERSION = 1

        private const val GOLDEN_GAMMA = -7046029254386353131L
        private const val NODE_GAMMA = -3335678366873096957L
        private const val VERSION_GAMMA = 6364136223846793005L
        private const val MIX_MULTIPLIER_ONE = -4658895280553007687L
        private const val MIX_MULTIPLIER_TWO = -7723592293110705685L
        private const val WORKSPACE_SALT = 0x13579BDF2468ACE0L
        private const val SPLIT_SALT = 0x02468ACE13579BDFL
        private const val DOUBLE_UNIT = 1.1102230246251565e-16
    }
}
