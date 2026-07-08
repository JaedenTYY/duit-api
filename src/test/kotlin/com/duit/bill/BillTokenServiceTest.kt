package com.duit.bill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BillTokenServiceTest {
    private val tokenService = BillTokenService()

    @Test
    fun `generates high entropy url safe tokens`() {
        val first = tokenService.newShareToken()
        val second = tokenService.newShareToken()

        assertNotEquals(first, second)
        assertEquals(43, first.length)
        assertTrue(first.matches(Regex("^[A-Za-z0-9_-]+$")))
    }
}
