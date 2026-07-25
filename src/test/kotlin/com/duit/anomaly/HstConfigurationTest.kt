package com.duit.anomaly

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HstConfigurationTest {
    @Test
    fun `size limit accepts zero and window size minus one`() {
        assertEquals(0, HstProperties(windowSize = 10, sizeLimit = 0).sizeLimit)
        assertEquals(9, HstProperties(windowSize = 10, sizeLimit = 9).sizeLimit)
        assertEquals(
            0,
            HalfSpaceTreeConfiguration(1, 2, 10, 0, 42, 2).sizeLimit
        )
        assertEquals(
            9,
            HalfSpaceTreeConfiguration(1, 2, 10, 9, 42, 2).sizeLimit
        )
    }

    @Test
    fun `size limit rejects window size and negative values`() {
        assertThrows(IllegalArgumentException::class.java) {
            HstProperties(windowSize = 10, sizeLimit = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HstProperties(windowSize = 10, sizeLimit = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HalfSpaceTreeConfiguration(1, 2, 10, 10, 42, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HalfSpaceTreeConfiguration(1, 2, 10, -1, 42, 2)
        }
    }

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
