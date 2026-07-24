package com.duit.anomaly

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HstConfigurationTest {
    @Test
    fun `invalid resource and score settings are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { HstProperties(treeCount = 0) }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(maxDepth = 0) }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(windowSize = 1) }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(sizeLimit = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            HstProperties(windowSize = 10, sizeLimit = 11)
        }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(threshold = -0.01) }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(threshold = 1.01) }
        assertThrows(IllegalArgumentException::class.java) { HstProperties(amountReferenceMyr = 0.0) }
        assertThrows(IllegalArgumentException::class.java) {
            HstProperties(windowSize = 100, bootstrapLimit = 99)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HstProperties(treeCount = 100, maxDepth = 30, windowSize = 10_000)
        }
    }
}
