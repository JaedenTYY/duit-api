package com.duit.anomaly

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StreamingHalfSpaceTreesTest {
    @Test
    fun `same seed and configuration generate identical traversal paths`() {
        val first = StreamingHalfSpaceTrees(configuration())
        val second = StreamingHalfSpaceTrees(configuration())
        val vector = vector(0.1, 0.9)

        assertEquals(
            (0 until configuration().treeCount).map { first.traversalPath(it, vector) },
            (0 until configuration().treeCount).map { second.traversalPath(it, vector) }
        )
    }

    @Test
    fun `different seeds generate different ensembles`() {
        val first = StreamingHalfSpaceTrees(configuration(seed = 41))
        val second = StreamingHalfSpaceTrees(configuration(seed = 42))
        val vector = vector(0.1, 0.9)

        assertNotEquals(
            (0 until configuration().treeCount).map { first.traversalPath(it, vector) },
            (0 until configuration().treeCount).map { second.traversalPath(it, vector) }
        )
    }

    @Test
    fun `initial observations populate reference masses and remain cold start`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        val first = algorithm.observe(algorithm.initialState(), vector(0.2, 0.2))

        assertTrue(first.coldStart)
        assertNull(first.rawMassDepthScore)
        assertEquals(1, first.state.referenceSamples)
        assertEquals(0, first.state.latestSamples)
        assertTrue(first.state.trees.all { it.reference.values.sum() == 5 })
        assertTrue(first.state.trees.all { it.latest.isEmpty() })
    }

    @Test
    fun `complete initial window is still cold and next observation is first scoreable`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        var state = algorithm.initialState()
        repeat(3) {
            val result = algorithm.observe(state, vector(0.2, 0.2))
            assertTrue(result.coldStart)
            state = result.state
        }

        val fourth = algorithm.observe(state, vector(0.2, 0.2))
        assertTrue(fourth.coldStart)
        assertEquals(4, fourth.state.referenceSamples)
        assertFalse(fourth.state.coldStart)

        val fifth = algorithm.observe(fourth.state, vector(0.2, 0.2))
        assertFalse(fifth.coldStart)
        assertNotNull(fifth.rawMassDepthScore)
        assertEquals(1, fifth.state.latestSamples)
    }

    @Test
    fun `score is computed before current sample updates latest masses`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        var state = trainedState(algorithm, vector(0.1, 0.1))
        val unusual = vector(0.95, 0.95)

        val first = algorithm.observe(state, unusual)
        state = first.state
        val second = algorithm.observe(state, unusual)

        assertEquals(first.rawMassDepthScore, second.rawMassDepthScore)
        assertEquals(first.normalizedAnomalyScore, second.normalizedAnomalyScore)
        assertEquals(1, first.state.latestSamples)
        assertEquals(2, second.state.latestSamples)
    }

    @Test
    fun `latest masses update after scoring and rotate exactly at window boundary`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 3))
        var state = trainedState(algorithm, vector(0.2, 0.2))
        val latestVector = vector(0.8, 0.8)

        repeat(2) {
            val result = algorithm.observe(state, latestVector)
            state = result.state
            assertEquals(it + 1, state.latestSamples)
            assertTrue(state.trees.any { tree -> tree.latest.isNotEmpty() })
            assertEquals(0, state.windowsRotated)
        }

        val boundary = algorithm.observe(state, latestVector)
        assertFalse(boundary.coldStart)
        assertEquals(0, boundary.state.latestSamples)
        assertEquals(1, boundary.state.windowsRotated)
        assertTrue(boundary.state.trees.all { it.latest.isEmpty() })
        assertTrue(boundary.state.trees.all { tree -> tree.reference.values.max() == 3 })
    }

    @Test
    fun `two complete latest windows rotate independently`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 3))
        var state = trainedState(algorithm, vector(0.2, 0.2))

        repeat(3) { state = algorithm.observe(state, vector(0.8, 0.8)).state }
        val firstReference = state.trees.map { it.reference }
        repeat(3) { state = algorithm.observe(state, vector(0.4, 0.4)).state }

        assertEquals(2, state.windowsRotated)
        assertEquals(0, state.latestSamples)
        assertNotEquals(firstReference, state.trees.map { it.reference })
        assertTrue(state.trees.all { it.latest.isEmpty() })
    }

    @Test
    fun `common regions score lower than sparse regions`() {
        val algorithm = StreamingHalfSpaceTrees(
            configuration(treeCount = 8, depth = 6, windowSize = 20, sizeLimit = 1)
        )
        val state = trainedState(algorithm, vector(0.1, 0.1))

        val common = algorithm.observe(state, vector(0.1, 0.1))
        val sparse = algorithm.observe(state, vector(0.95, 0.95))

        assertTrue(common.normalizedAnomalyScore < sparse.normalizedAnomalyScore)
        assertTrue(common.rawMassDepthScore!! > sparse.rawMassDepthScore!!)
    }

    @Test
    fun `normalized scores remain inside unit interval`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        val state = trainedState(algorithm, vector(0.25, 0.25))

        listOf(vector(0.0, 0.0), vector(0.5, 0.5), vector(1.0, 1.0)).forEach {
            assertTrue(algorithm.observe(state, it).normalizedAnomalyScore in 0.0..1.0)
        }
    }

    @Test
    fun `invalid dimensions fail clearly`() {
        val algorithm = StreamingHalfSpaceTrees(configuration())
        val error = assertThrows(IllegalArgumentException::class.java) {
            algorithm.observe(algorithm.initialState(), HstFeatureVector(listOf(0.5)))
        }

        assertTrue(error.message!!.contains("Expected 2"))
    }

    @Test
    fun `NaN infinity and out of range values are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            HstFeatureVector(listOf(Double.NaN, 0.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HstFeatureVector(listOf(Double.POSITIVE_INFINITY, 0.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HstFeatureVector(listOf(-0.01, 0.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HstFeatureVector(listOf(0.5, 1.01))
        }
    }

    @Test
    fun `sparse storage grows with visited paths rather than complete trees`() {
        val config = configuration(treeCount = 5, depth = 12, windowSize = 4, sizeLimit = 1)
        val algorithm = StreamingHalfSpaceTrees(config)
        var state = algorithm.initialState()
        repeat(config.windowSize) {
            state = algorithm.observe(state, vector(it / 4.0, 1.0 - it / 4.0)).state
        }

        val storedNodes = state.trees.sumOf { it.reference.size + it.latest.size }
        val visitedUpperBound = config.treeCount * config.windowSize * (config.maxDepth + 1)
        val completeTreeNodes = config.treeCount * ((1 shl (config.maxDepth + 1)) - 1)

        assertTrue(storedNodes <= visitedUpperBound)
        assertTrue(storedNodes < completeTreeNodes / 10)
    }

    @Test
    fun `per observation traversal work is bounded by tree count times depth`() {
        val config = configuration(treeCount = 7, depth = 9, windowSize = 4, sizeLimit = 1)
        val algorithm = StreamingHalfSpaceTrees(config)
        val state = trainedState(algorithm, vector(0.2, 0.2))
        val result = algorithm.observe(state, vector(0.8, 0.8))

        assertTrue(result.traversalSteps <= 2 * config.treeCount * (config.maxDepth + 1))
        assertTrue(
            result.traversalSteps <
                config.treeCount * ((1 shl (config.maxDepth + 1)) - 1)
        )
    }

    @Test
    fun `ordinary updates touch existing mass maps and rotation swaps maps without rebuilding trees`() {
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 3))
        var state = trainedState(algorithm, vector(0.2, 0.2))
        val referenceMaps = state.trees.map { it.reference }
        val latestMaps = state.trees.map { it.latest }

        val first = algorithm.observe(state, vector(0.8, 0.8))
        first.state.trees.forEachIndexed { index, masses ->
            assertSame(referenceMaps[index], masses.reference)
            assertSame(latestMaps[index], masses.latest)
        }
        state = algorithm.observe(first.state, vector(0.8, 0.8)).state
        val mapsBeforeRotation = state.trees.map { it.latest }

        val rotated = algorithm.observe(state, vector(0.8, 0.8))
        rotated.state.trees.forEachIndexed { index, masses ->
            assertSame(mapsBeforeRotation[index], masses.reference)
            assertTrue(masses.latest.isEmpty())
        }
    }

    @Test
    fun `serialization round trip preserves subsequent scoring behaviour`() {
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        var state = algorithm.initialState()
        repeat(6) { state = algorithm.observe(state, vector(0.2, 0.2)).state }
        val restored: HalfSpaceTreeState = mapper.readValue(mapper.writeValueAsString(state))

        val expected = algorithm.observe(state, vector(0.9, 0.9))
        val actual = algorithm.observe(restored, vector(0.9, 0.9))

        assertEquals(expected.rawMassDepthScore, actual.rawMassDepthScore)
        assertEquals(expected.normalizedAnomalyScore, actual.normalizedAnomalyScore)
        assertEquals(expected.state, actual.state)
    }

    @Test
    fun `partially learned state continues reference learning after restart`() {
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val algorithm = StreamingHalfSpaceTrees(configuration(windowSize = 4))
        var state = algorithm.initialState()
        repeat(2) { state = algorithm.observe(state, vector(0.2, 0.2)).state }
        val restored: HalfSpaceTreeState = mapper.readValue(mapper.writeValueAsString(state))

        val third = algorithm.observe(restored, vector(0.2, 0.2))
        val fourth = algorithm.observe(third.state, vector(0.2, 0.2))
        val fifth = algorithm.observe(fourth.state, vector(0.2, 0.2))

        assertTrue(third.coldStart)
        assertTrue(fourth.coldStart)
        assertFalse(fifth.coldStart)
    }

    @Test
    fun `fixed vectors have stable deterministic paths and scores`() {
        val algorithm = StreamingHalfSpaceTrees(configuration())
        val input = vector(0.25, 0.75)
        val paths = (0 until configuration().treeCount).map { algorithm.traversalPath(it, input) }
        var state = algorithm.initialState()
        repeat(configuration().windowSize) {
            state = algorithm.observe(state, vector(0.2, 0.8)).state
        }
        val scored = algorithm.observe(state, input)

        assertEquals(
            listOf(
                listOf(1L, 2L, 5L, 10L, 21L),
                listOf(1L, 2L, 5L, 10L, 20L),
                listOf(1L, 3L, 6L, 13L, 26L)
            ),
            paths
        )
        assertEquals(2.0 / 3.0, scored.normalizedAnomalyScore, 1e-15)
    }

    private fun trainedState(
        algorithm: StreamingHalfSpaceTrees,
        normal: HstFeatureVector
    ): HalfSpaceTreeState {
        var state = algorithm.initialState()
        repeat(algorithm.configuration.windowSize) {
            state = algorithm.observe(state, normal).state
        }
        return state
    }

    private fun configuration(
        treeCount: Int = 3,
        depth: Int = 4,
        windowSize: Int = 4,
        sizeLimit: Int = 1,
        seed: Long = 42
    ) = HalfSpaceTreeConfiguration(
        treeCount = treeCount,
        maxDepth = depth,
        windowSize = windowSize,
        sizeLimit = sizeLimit,
        randomSeed = seed,
        featureCount = 2
    )

    private fun vector(first: Double, second: Double) =
        HstFeatureVector(listOf(first, second))
}
