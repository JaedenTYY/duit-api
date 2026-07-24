package com.duit.anomaly

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
}
