package com.duit.anomaly

import com.fasterxml.jackson.annotation.JsonIgnore

data class HalfSpaceTreeMassState(
    val reference: MutableMap<Long, Int> = mutableMapOf(),
    val latest: MutableMap<Long, Int> = mutableMapOf()
)

data class HalfSpaceTreeState(
    val configuration: HalfSpaceTreeConfiguration,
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

    init {
        require(samplesSeen >= 0) { "samplesSeen must not be negative" }
        require(referenceSamples in 0..configuration.windowSize) {
            "referenceSamples must be between 0 and windowSize"
        }
        require(latestSamples in 0 until configuration.windowSize) {
            "latestSamples must be between 0 and windowSize - 1"
        }
        require(windowsRotated >= 0) { "windowsRotated must not be negative" }
        require(trees.size == configuration.treeCount) {
            "Tree mass state count ${trees.size} does not match configured tree count ${configuration.treeCount}"
        }
    }
}
