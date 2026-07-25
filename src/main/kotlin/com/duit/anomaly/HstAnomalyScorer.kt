package com.duit.anomaly

import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

data class HstScoringOutcome(
    val scoring: AnomalyScoringResult,
    val state: HalfSpaceTreeState,
    val traversalSteps: Int
)

@Component
class HstAnomalyScorer(
    properties: AnomalyProperties
) {
    private val threshold =
        BigDecimal.valueOf(properties.hst.threshold).setScale(SCORE_SCALE, RoundingMode.HALF_UP)
    private val configuration =
        properties.hst.algorithmConfiguration(HstFeatureProjector.FEATURE_NAMES.size)
    val identity = HstModelIdentity(
        algorithm = ALGORITHM,
        modelVersion = MODEL_VERSION,
        algorithmImplementationVersion =
            StreamingHalfSpaceTrees.ALGORITHM_IMPLEMENTATION_VERSION,
        featureSchemaVersion = HstFeatureProjector.FEATURE_SCHEMA_VERSION,
        featureNames = HstFeatureProjector.FEATURE_NAMES,
        projectionVersion = HstFeatureProjector.PROJECTION_VERSION,
        amountReferenceMyr = normalizeFiniteDecimal(properties.hst.amountReferenceMyr),
        zoneId = properties.normalizedZoneId,
        treeConfiguration = configuration
    )
    private val algorithm = StreamingHalfSpaceTrees(configuration)

    fun initialState(): HalfSpaceTreeState = algorithm.initialState().copy(identity = identity)

    fun isCompatible(model: OnlineAnomalyModel): Boolean {
        val state = model.hst ?: return false
        return model.algorithm == ALGORITHM &&
            model.modelVersion == MODEL_VERSION &&
            state.identity == identity &&
            state.configuration == configuration &&
            model.observationCount == state.samplesSeen &&
            state.hasValidInvariants()
    }

    fun observe(
        modelFeatures: HstFeatureVector,
        explanationFeatures: AnomalyFeatureVector,
        state: HalfSpaceTreeState
    ): HstScoringOutcome {
        val observation = algorithm.observe(state, modelFeatures)
        val score = BigDecimal.valueOf(observation.normalizedAnomalyScore)
            .setScale(SCORE_SCALE, RoundingMode.HALF_UP)
        val reasonCode = explanationFeatures.reasonCodes.firstOrNull()
        val explanation = explanation(explanationFeatures)

        return HstScoringOutcome(
            scoring = AnomalyScoringResult(
                score = score,
                threshold = threshold,
                rawHstMassDepthScore = observation.rawMassDepthScore,
                title = title(reasonCode),
                explanation = explanation,
                features = explanationFeatures,
                isAnomaly = !observation.coldStart && score >= threshold,
                coldStart = observation.coldStart
            ),
            state = observation.state,
            traversalSteps = observation.traversalSteps
        )
    }

    private fun title(reasonCode: String?): String = when (reasonCode) {
        TransactionFeatureExtractor.AMOUNT_REASON -> "Unusually large transaction"
        TransactionFeatureExtractor.MERCHANT_REASON -> "Unusual merchant"
        TransactionFeatureExtractor.CATEGORY_REASON -> "Unusual spending category"
        TransactionFeatureExtractor.TIME_REASON -> "Transaction at an unusual time"
        TransactionFeatureExtractor.VELOCITY_REASON -> "High spending velocity"
        TransactionFeatureExtractor.DRIFT_REASON -> "Spending pattern is trending upward"
        else -> "Unusual transaction detected"
    }

    private fun explanation(features: AnomalyFeatureVector): String {
        val comparisons = features.reasonCodes.take(3).map { reason ->
            when (reason) {
                TransactionFeatureExtractor.AMOUNT_REASON ->
                    "its amount is unusually high"
                TransactionFeatureExtractor.MERCHANT_REASON ->
                    "${features.merchantName} is uncommon"
                TransactionFeatureExtractor.CATEGORY_REASON ->
                    "${features.categoryName} is unusual"
                TransactionFeatureExtractor.TIME_REASON ->
                    "it occurred at an unusual time"
                TransactionFeatureExtractor.VELOCITY_REASON ->
                    "recent spending velocity is unusually high"
                TransactionFeatureExtractor.DRIFT_REASON ->
                    "recent transaction amounts have been gradually increasing"
                else -> "it differs from earlier spending behaviour"
            }
        }
        val details = when (comparisons.size) {
            0 -> "it differs from earlier spending behaviour"
            1 -> comparisons.first()
            2 -> "${comparisons[0]} and ${comparisons[1]}"
            else -> "${comparisons[0]}, ${comparisons[1]}, and ${comparisons[2]}"
        }
        return "This transaction received a high Half-Space Trees anomaly score. " +
            "Compared with your earlier activity, $details."
    }

    companion object {
        const val ALGORITHM = "STREAMING_HALF_SPACE_TREES"
        const val MODEL_VERSION = 2
        private const val SCORE_SCALE = 6

        private fun normalizeFiniteDecimal(value: Double): String {
            require(value.isFinite()) { "Model identity values must be finite" }
            return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
        }
    }
}
