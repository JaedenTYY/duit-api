package com.duit.insight

import com.duit.financial.ReportingPeriodPolicy
import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.privacy.DeletionGuard
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import io.r2dbc.spi.Row
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

data class InsightSchedulePreference(val enabled: Boolean, val timeZone: String)
data class InsightScheduleStatus(val enabled: Boolean, val timeZone: String, val schedulerAvailable: Boolean)

data class EnabledInsightSchedule(
    val userId: UUID,
    val preference: InsightSchedulePreference,
    val completedPeriodStart: LocalDate?
)

@Repository
class WeeklyInsightScheduleRepository(
    private val database: DatabaseClient,
    private val deletionGuard: DeletionGuard
) {
    fun get(userId: UUID): Mono<InsightSchedulePreference> =
        database.sql("SELECT enabled, time_zone FROM weekly_insight_schedules WHERE user_id = :userId")
            .bind("userId", userId)
            .map { row, _ -> mapPreference(row) }.one()
            .defaultIfEmpty(InsightSchedulePreference(false, "Asia/Kuala_Lumpur"))

    fun save(userId: UUID, preference: InsightSchedulePreference): Mono<InsightSchedulePreference> {
        if (preference.timeZone !in ZoneId.getAvailableZoneIds()) {
            return Mono.error(ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a valid IANA time zone"))
        }
        return deletionGuard.ensureActive(userId).then(
            database.sql(
                """
                INSERT INTO weekly_insight_schedules (user_id, enabled, time_zone)
                VALUES (:userId, :enabled, :zone)
                ON CONFLICT (user_id) DO UPDATE SET enabled = EXCLUDED.enabled,
                    time_zone = EXCLUDED.time_zone
                RETURNING enabled, time_zone
                """.trimIndent()
            )
                .bind("userId", userId)
                .bind("enabled", preference.enabled)
                .bind("zone", preference.timeZone)
                .map { row, _ -> mapPreference(row) }.one()
        )
    }

    fun enabled(): Flux<EnabledInsightSchedule> = database.sql(
        """
        SELECT user_id, enabled, time_zone, completed_period_start
        FROM weekly_insight_schedules WHERE enabled ORDER BY user_id
        """.trimIndent()
    ).map { row, _ ->
        EnabledInsightSchedule(
            requireNotNull(row.get("user_id", UUID::class.java)),
            mapPreference(row),
            row.get("completed_period_start", LocalDate::class.java)
        )
    }.all()

    fun markComplete(userId: UUID, timeZone: String, start: LocalDate): Mono<Void> =
        database.sql(
            """
            UPDATE weekly_insight_schedules SET completed_period_start = :start
            WHERE user_id = :userId AND enabled AND time_zone = :zone
                AND (completed_period_start IS NULL OR completed_period_start < :start)
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("zone", timeZone)
            .bind("start", start)
            .fetch().rowsUpdated().then()

    private fun mapPreference(row: Row) = InsightSchedulePreference(
        requireNotNull(row.get("enabled", Boolean::class.javaObjectType)),
        requireNotNull(row.get("time_zone", String::class.java))
    )
}

@Component
@ConditionalOnProperty(prefix = "insight", name = ["weekly-schedule-enabled"], havingValue = "true")
class WeeklyInsightScheduler(
    private val schedules: WeeklyInsightScheduleRepository,
    private val generator: WeeklyInsightGeneratorService,
    private val reportingPeriod: ReportingPeriodPolicy,
    private val deletionGuard: DeletionGuard,
    private val rateLimits: RateLimitCoordinator,
    private val redis: ReactiveStringRedisTemplate,
    private val consents: ConsentService,
    private val clock: Clock
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "15m")
    fun generateDue(): Mono<Void> = Mono.defer {
        schedules.enabled()
            .filterWhen { consents.isGranted(it.userId, ConsentPurpose.weekly_insight) }
            .flatMap({ schedule ->
                val zone = schedule.preference.timeZone
                val period = reportingPeriod.completedWeek(clock, ZoneId.of(zone))
                val userId = schedule.userId
                if (schedule.completedPeriodStart?.let { it >= period.periodStart } == true) {
                    return@flatMap Mono.empty()
                }
                redis.opsForValue()
                    .setIfAbsent("duit:insights:weekly:$userId:${period.periodStart}", "1", Duration.ofMinutes(20))
                    .filter { it }
                    .flatMap {
                        schedules.get(userId).filter { it == schedule.preference }
                    }
                    .flatMap {
                        deletionGuard.ensureActive(userId).then(
                            rateLimits.protect(
                                RateLimitPolicyNames.INSIGHT_GENERATION,
                                RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
                            ) { generator.generateCompletedWeek(userId, period) }
                        ).then(schedules.markComplete(userId, zone, period.periodStart))
                    }
                    .onErrorResume {
                        logger.warn("Scheduled weekly insight did not complete for a due account")
                        Mono.empty()
                    }
            }, 2)
            .then()
    }
}
