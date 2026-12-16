package com.duit.financial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.Duration
import java.time.ZoneOffset

class ReportingPeriodPolicyTest {
    private val policy = ReportingPeriodPolicy()

    @Test
    fun `month uses Malaysian half-open boundaries across UTC year boundary`() {
        val period = policy.month(2026, 1)
        assertEquals(Instant.parse("2025-12-31T16:00:00Z"), period.from)
        assertEquals(Instant.parse("2026-01-31T16:00:00Z"), period.to)
    }

    @Test
    fun `leap February uses Malaysian midnight`() {
        val period = policy.month(2028, 2)
        assertEquals(Instant.parse("2028-01-31T16:00:00Z"), period.from)
        assertEquals(Instant.parse("2028-02-29T16:00:00Z"), period.to)
    }

    @Test
    fun `weekly period is seven Malaysian calendar days and half open`() {
        val clock = Clock.fixed(Instant.parse("2026-07-09T16:30:00Z"), ZoneOffset.UTC)
        val period = policy.currentWeek(clock)
        assertEquals("2026-07-04", period.periodStart.toString())
        assertEquals("2026-07-10", period.periodEnd.toString())
        assertEquals(Instant.parse("2026-07-03T16:00:00Z"), period.current.from)
        assertEquals(Instant.parse("2026-07-10T16:00:00Z"), period.current.to)
        assertEquals(period.current.from, period.previous.to)
    }
    @Test
    fun `completed user week respects daylight saving and excludes the new week`() {
        val clock = Clock.fixed(Instant.parse("2026-03-09T12:30:00Z"), ZoneOffset.UTC)
        val period = policy.completedWeek(clock, ZoneId.of("America/New_York"))
        assertEquals("2026-03-02", period.periodStart.toString())
        assertEquals("2026-03-08", period.periodEnd.toString())
        assertEquals(Instant.parse("2026-03-09T04:00:00Z"), period.current.to)
        assertEquals(Duration.ofHours(167), Duration.between(period.current.from, period.current.to))
        assertEquals(period.current.from, period.previous.to)
    }
}
