package com.duit.financial

import org.springframework.stereotype.Component
import java.time.Clock
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

data class InstantPeriod(val from: Instant, val to: Instant)

data class WeeklyReportingPeriod(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val current: InstantPeriod,
    val previous: InstantPeriod
)

@Component
class ReportingPeriodPolicy {
    val zoneId: ZoneId = ZoneId.of("Asia/Kuala_Lumpur")

    fun month(year: Int, month: Int): InstantPeriod {
        val yearMonth = YearMonth.of(year, month)
        return InstantPeriod(
            from = yearMonth.atDay(1).atStartOfDay(zoneId).toInstant(),
            to = yearMonth.plusMonths(1).atDay(1).atStartOfDay(zoneId).toInstant()
        )
    }

    fun currentWeek(clock: Clock): WeeklyReportingPeriod =
        weekEnding(LocalDate.now(clock.withZone(zoneId)), zoneId)

    fun completedWeek(clock: Clock, userZone: ZoneId): WeeklyReportingPeriod {
        val currentMonday = LocalDate.now(clock.withZone(userZone))
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return weekEnding(currentMonday.minusDays(1), userZone)
    }

    fun weekEnding(periodEnd: LocalDate, zoneId: ZoneId = this.zoneId): WeeklyReportingPeriod {
        val periodStart = periodEnd.minusDays(6)
        val currentFrom = periodStart.atStartOfDay(zoneId).toInstant()
        val currentTo = periodEnd.plusDays(1).atStartOfDay(zoneId).toInstant()
        val previousFrom = periodStart.minusDays(7).atStartOfDay(zoneId).toInstant()
        return WeeklyReportingPeriod(
            periodStart = periodStart,
            periodEnd = periodEnd,
            current = InstantPeriod(currentFrom, currentTo),
            previous = InstantPeriod(previousFrom, currentFrom)
        )
    }
}
