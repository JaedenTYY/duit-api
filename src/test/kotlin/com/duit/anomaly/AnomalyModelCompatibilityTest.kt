package com.duit.anomaly

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnomalyModelCompatibilityTest {
    private val properties = AnomalyProperties(
        hst = HstProperties(
            treeCount = 3,
            maxDepth = 4,
            windowSize = 4,
            sizeLimit = 1,
            threshold = 0.8,
            randomSeed = 42,
            bootstrapLimit = 8
        )
    )
    private val scorer = HstAnomalyScorer(properties)

    @Test
    fun `legacy model JSON deserializes safely and is not treated as trained HST`() {
        val legacyJson =
            """{"observationCount":30,"merchantCounts":{"legacy":4},"dismissedSignatures":{"x":2}}"""
        val model: OnlineAnomalyModel =
            jacksonObjectMapper().findAndRegisterModules().readValue(legacyJson)

        assertNull(model.algorithm)
        assertNull(model.modelVersion)
        assertNull(model.hst)
        assertEquals(30, model.observationCount)
        assertFalse(scorer.isCompatible(model))
    }

    @Test
    fun `HST version one JSON deserializes safely and requires rebuild`() {
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val versionOneJson = mapper.writeValueAsString(
            OnlineAnomalyModel(
                algorithm = HstAnomalyScorer.ALGORITHM,
                modelVersion = 1,
                hst = scorer.initialState().copy(identity = null)
            )
        ).replace(""""identity":null,""", "")
        val model: OnlineAnomalyModel =
            mapper.readValue(versionOneJson)

        assertNull(model.hst!!.identity)
        assertFalse(scorer.isCompatible(model))
    }

    @Test
    fun `threshold and bootstrap changes do not rebuild compatible state`() {
        val model = compatibleModel()
        val thresholdOnly = HstAnomalyScorer(properties(threshold = 0.45))
        val bootstrapOnly = HstAnomalyScorer(properties(bootstrapLimit = 12))

        assertTrue(thresholdOnly.isCompatible(model))
        assertTrue(bootstrapOnly.isCompatible(model))
    }

    @Test
    fun `amount reference and zone changes require rebuild`() {
        val model = compatibleModel()

        assertFalse(
            HstAnomalyScorer(properties(amountReferenceMyr = 20_000.0)).isCompatible(model)
        )
        assertFalse(
            HstAnomalyScorer(properties(zoneId = "UTC")).isCompatible(model)
        )
    }

    @Test
    fun `feature schema order and projection formula changes require rebuild`() {
        val model = compatibleModel()
        val state = requireNotNull(model.hst)
        val identity = requireNotNull(state.identity)
        val incompatibleIdentities = listOf(
            identity.copy(featureSchemaVersion = identity.featureSchemaVersion + 1),
            identity.copy(featureNames = identity.featureNames.reversed()),
            identity.copy(projectionVersion = identity.projectionVersion + 1),
            identity.copy(
                algorithmImplementationVersion = identity.algorithmImplementationVersion + 1
            )
        )

        incompatibleIdentities.forEach { incompatible ->
            assertFalse(
                scorer.isCompatible(
                    model.copy(hst = state.copy(identity = incompatible))
                )
            )
        }
    }

    @Test
    fun `every tree configuration change requires rebuild`() {
        val model = compatibleModel()
        val changedScorers = listOf(
            HstAnomalyScorer(properties(treeCount = 4)),
            HstAnomalyScorer(properties(maxDepth = 5)),
            HstAnomalyScorer(properties(windowSize = 5, sizeLimit = 1)),
            HstAnomalyScorer(properties(sizeLimit = 2)),
            HstAnomalyScorer(properties(randomSeed = 43))
        )

        changedScorers.forEach { assertFalse(it.isCompatible(model)) }

        val state = requireNotNull(model.hst)
        val identity = requireNotNull(state.identity)
        val changedFeatureCount = identity.treeConfiguration.copy(
            featureCount = identity.treeConfiguration.featureCount + 1
        )
        assertFalse(
            scorer.isCompatible(
                model.copy(
                    hst = state.copy(
                        configuration = changedFeatureCount,
                        identity = identity.copy(treeConfiguration = changedFeatureCount)
                    )
                )
            )
        )
    }

    @Test
    fun `malformed but deserializable mass states are incompatible`() {
        val model = trainedModel()
        val state = requireNotNull(model.hst)
        val first = state.trees.first()
        val maximumNodeId = (1L shl (state.configuration.maxDepth + 1)) - 1
        fun withFirstReference(reference: MutableMap<Long, Int>) =
            state.copy(
                trees = listOf(first.copy(reference = reference)) + state.trees.drop(1)
            )

        val invalidStates = listOf(
            state.copy(trees = state.trees.dropLast(1)),
            withFirstReference(mutableMapOf(1L to -1)),
            withFirstReference(mutableMapOf(1L to 0)),
            withFirstReference(mutableMapOf(0L to state.referenceSamples)),
            withFirstReference(mutableMapOf(maximumNodeId + 1 to state.referenceSamples)),
            withFirstReference(mutableMapOf(1L to state.referenceSamples + 1)),
            state.copy(trees = state.trees.map { it.copy(reference = mutableMapOf()) }),
            state.copy(latestSamples = 1),
            state.copy(samplesSeen = state.samplesSeen + 1)
        )

        invalidStates.forEach { invalid ->
            val restored: HalfSpaceTreeState = jacksonObjectMapper().findAndRegisterModules()
                .readValue(jacksonObjectMapper().findAndRegisterModules().writeValueAsString(invalid))
            assertFalse(scorer.isCompatible(model.copy(hst = restored)))
        }
    }

    @Test
    fun `opaque corrupt JSON configuration falls back to empty rebuild marker`() {
        val repository = AnomalyModelRepository(
            mockk(relaxed = true),
            jacksonObjectMapper().findAndRegisterModules()
        )
        val corruptJson =
            """
            {
              "algorithm":"${HstAnomalyScorer.ALGORITHM}",
              "modelVersion":2,
              "observationCount":4,
              "hst":{
                "configuration":{
                  "treeCount":3,
                  "maxDepth":4,
                  "windowSize":4,
                  "sizeLimit":4,
                  "randomSeed":42,
                  "featureCount":11
                }
              }
            }
            """.trimIndent()

        val model = repository.deserializeState(corruptJson)

        assertNull(model.algorithm)
        assertNull(model.hst)
        assertFalse(scorer.isCompatible(model))
    }

    @Test
    fun `dismissal feedback leaves raw HST scoring unchanged`() {
        val algorithm = StreamingHalfSpaceTrees(scorer.initialState().configuration)
        var state = algorithm.initialState()
        val normal = HstFeatureVector(List(HstFeatureProjector.FEATURE_NAMES.size) { 0.2 })
        repeat(properties.hst.windowSize) {
            state = algorithm.observe(state, normal).state
        }
        val features = AnomalyFeatureVector(reasonCodes = listOf(TransactionFeatureExtractor.AMOUNT_REASON))
        val first = scorer.observe(normal, features, state)
        val feedbackModel = OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = state,
            dismissedSignatures = mapOf(features.feedbackSignature to 100)
        )
        val second = scorer.observe(normal, features, requireNotNull(feedbackModel.hst))

        assertEquals(first.scoring.rawHstMassDepthScore, second.scoring.rawHstMassDepthScore)
        assertEquals(first.scoring.score, second.scoring.score)
        assertEquals(first.scoring.isAnomaly, second.scoring.isAnomaly)
    }

    private fun compatibleModel() = OnlineAnomalyModel(
        algorithm = HstAnomalyScorer.ALGORITHM,
        modelVersion = HstAnomalyScorer.MODEL_VERSION,
        hst = scorer.initialState()
    )

    private fun trainedModel(): OnlineAnomalyModel {
        val algorithm = StreamingHalfSpaceTrees(scorer.initialState().configuration)
        var state = scorer.initialState()
        val vector = HstFeatureVector(List(HstFeatureProjector.FEATURE_NAMES.size) { 0.2 })
        repeat(properties.hst.windowSize) {
            state = algorithm.observe(state, vector).state
        }
        return OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = state,
            observationCount = state.samplesSeen
        )
    }

    private fun properties(
        threshold: Double = 0.8,
        bootstrapLimit: Int = 8,
        amountReferenceMyr: Double = 10_000.0,
        zoneId: String = "Asia/Kuala_Lumpur",
        treeCount: Int = 3,
        maxDepth: Int = 4,
        windowSize: Int = 4,
        sizeLimit: Int = 1,
        randomSeed: Long = 42
    ) = AnomalyProperties(
        zoneId = zoneId,
        hst = HstProperties(
            treeCount = treeCount,
            maxDepth = maxDepth,
            windowSize = windowSize,
            sizeLimit = sizeLimit,
            threshold = threshold,
            randomSeed = randomSeed,
            amountReferenceMyr = amountReferenceMyr,
            bootstrapLimit = maxOf(bootstrapLimit, windowSize)
        )
    )
}
