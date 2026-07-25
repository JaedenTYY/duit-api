package com.duit.anomaly

import com.fasterxml.jackson.annotation.JsonIgnore

data class HalfSpaceTreeMassState(
    val reference: MutableMap<Long, Int> = mutableMapOf(),
    val latest: MutableMap<Long, Int> = mutableMapOf()
)

data class HstModelIdentity(
    val algorithm: String,
    val modelVersion: Int,
    val algorithmImplementationVersion: Int,
    val featureSchemaVersion: Int,
    val featureNames: List<String>,
    val projectionVersion: Int,
    val amountReferenceMyr: String,
    val zoneId: String,
    val treeConfiguration: HalfSpaceTreeConfiguration
)

data class HalfSpaceTreeState(
    val configuration: HalfSpaceTreeConfiguration,
    val identity: HstModelIdentity? = null,
    val samplesSeen: Long = 0,
    val referenceSamples: Int = 0,
    val latestSamples: Int = 0,
    val windowsRotated: Long = 0,
    val trees: List<HalfSpaceTreeMassState> =
        List(configuration.treeCount) { HalfSpaceTreeMassState() }
) {
    @get:JsonIgnore
    val coldStart: Boolean
        get() = referenceSamples < configuration.windowSize

    fun hasValidInvariants(): Boolean {
        val windowSize = configuration.windowSize
        if (samplesSeen < 0 || windowsRotated < 0) return false
        if (referenceSamples !in 0..windowSize) return false
        if (latestSamples !in 0 until windowSize) return false
        if (trees.size != configuration.treeCount) return false

        val learning = referenceSamples < windowSize
        if (learning) {
            if (latestSamples != 0 || windowsRotated != 0L) return false
            if (samplesSeen != referenceSamples.toLong()) return false
        } else {
            val expectedSamples =
                windowSize.toLong() +
                    windowsRotated * windowSize.toLong() +
                    latestSamples.toLong()
            if (samplesSeen != expectedSamples) return false
        }

        val maximumNodeId = (1L shl (configuration.maxDepth + 1)) - 1L
        return trees.all { tree ->
            validMassMap(tree.reference, referenceSamples, maximumNodeId) &&
                validMassMap(tree.latest, latestSamples, maximumNodeId) &&
                rootMassMatches(tree.reference, referenceSamples) &&
                rootMassMatches(tree.latest, latestSamples)
        }
    }

    private fun validMassMap(
        masses: Map<Long, Int>,
        correspondingSamples: Int,
        maximumNodeId: Long
    ): Boolean =
        masses.all { (nodeId, mass) ->
            nodeId in 1..maximumNodeId &&
                mass > 0 &&
                mass <= correspondingSamples
        }

    private fun rootMassMatches(masses: Map<Long, Int>, samples: Int): Boolean =
        if (samples == 0) {
            masses.isEmpty()
        } else {
            masses[1L] == samples
        }
}
