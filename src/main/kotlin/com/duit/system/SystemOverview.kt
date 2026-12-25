package com.duit.system

import com.duit.auth.AccountAccessService
import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.micrometer.core.instrument.MeterRegistry
import io.r2dbc.spi.Readable
import io.swagger.v3.oas.annotations.Operation
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

data class SystemOverviewResponse(
    val runningSince: Instant,
    val accounts: AccountCounts,
    val days: List<DayCounts>,
    val routes: List<RouteCounts>,
    val services: List<ServiceCounts>,
    val errors: List<SystemErrorResponse>
)

data class AccountCounts(val approved: Long, val waiting: Long, val joinedThisWeek: Long)
data class DayCounts(val day: LocalDate, val requests: Long, val refused: Long, val failed: Long)
data class RouteCounts(val method: String, val route: String, val requests: Long, val failed: Long, val averageMs: Long)
data class ServiceCounts(val provider: String, val operation: String, val calls: Long, val failed: Long, val averageMs: Long)

/** The same failure is one entry however often it happened, so a noisy one can't push the others out. */
data class SystemErrorResponse(
    val times: Long,
    val lastAt: Instant,
    val source: String,
    val status: Int?,
    val message: String?,
    val errorType: String?,
    val location: String?,
    val lastRequestId: UUID?
)

@RestController
class SystemOverviewController(private val overview: SystemOverviewService) {
    @GetMapping("/system/overview")
    @Operation(
        operationId = "getSystemOverview",
        summary = "How the system is doing",
        description = "Approvers only; 404 for anyone else. Counts and errors, with no names, accounts or amounts."
    )
    suspend fun overview(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): ApiResponse<SystemOverviewResponse> =
        overview.read(userId).toApiResponse(exchange)
}

/** Reads the two system tables and counts accounts. It never opens a table that holds anyone's money. */
@Service
class SystemOverviewService(
    private val access: AccountAccessService,
    private val database: DatabaseClient,
    private val meters: MeterRegistry,
    private val clock: Clock
) {
    suspend fun read(userId: UUID): SystemOverviewResponse {
        access.requireApprover(userId)
        val today = LocalDate.ofInstant(clock.instant(), SystemLog.ZONE)
        return SystemOverviewResponse(
            runningSince = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().startTime),
            accounts = rows(
                """
                SELECT COUNT(*) FILTER (WHERE approved_at IS NOT NULL) AS approved,
                       COUNT(*) FILTER (WHERE approved_at IS NULL) AS waiting,
                       COUNT(*) FILTER (WHERE approved_at IS NOT NULL AND created_at >= NOW() - INTERVAL '7 days') AS joined
                FROM users WHERE is_active
                """
            ) { AccountCounts(it.number("approved"), it.number("waiting"), it.number("joined")) }.single(),
            days = rows(
                """
                SELECT d::date AS day, COALESCE(SUM(c.requests), 0)::bigint AS requests,
                       COALESCE(SUM(c.requests) FILTER (WHERE c.status BETWEEN 400 AND 499), 0)::bigint AS refused,
                       COALESCE(SUM(c.requests) FILTER (WHERE c.status >= 500), 0)::bigint AS failed
                FROM generate_series(:today::date - 13, :today::date, INTERVAL '1 day') d
                LEFT JOIN system_request_counts c ON c.day = d::date
                GROUP BY d ORDER BY d
                """, today
            ) { DayCounts(it.get("day", LocalDate::class.java)!!, it.number("requests"), it.number("refused"), it.number("failed")) },
            routes = rows(
                """
                SELECT method, route, SUM(requests)::bigint AS requests,
                       COALESCE(SUM(requests) FILTER (WHERE status >= 500), 0)::bigint AS failed,
                       (SUM(total_ms) / SUM(requests))::bigint AS average_ms
                FROM system_request_counts WHERE day > :today::date - 7
                GROUP BY method, route ORDER BY requests DESC, route, method LIMIT 10
                """, today
            ) { RouteCounts(it.text("method")!!, it.text("route")!!, it.number("requests"), it.number("failed"), it.number("average_ms")) },
            services = services(),
            errors = rows(
                """
                SELECT source, status, message, error_type, location, COUNT(*) AS times, MAX(occurred_at) AS last_at,
                       (ARRAY_AGG(request_id ORDER BY occurred_at DESC, id DESC))[1] AS last_request_id
                FROM system_errors GROUP BY source, status, message, error_type, location
                ORDER BY last_at DESC LIMIT 20
                """
            ) {
                SystemErrorResponse(
                    it.number("times"), it.get("last_at", Instant::class.java)!!, it.text("source")!!,
                    it.get("status", Int::class.javaObjectType), it.text("message"), it.text("error_type"), it.text("location"),
                    it.get("last_request_id", UUID::class.java)
                )
            }
        )
    }

    /** Google and other outside services, from the counters kept in memory since the last start. */
    private fun services() = meters.find("duit.provider.duration").timers()
        .groupBy { it.id.getTag("provider").orEmpty() to it.id.getTag("operation").orEmpty() }
        .map { (name, timers) ->
            val calls = timers.sumOf { it.count() }
            ServiceCounts(
                name.first, name.second, calls,
                failed = timers.filter { it.id.getTag("outcome") !in setOf("success", "cancelled") }.sumOf { it.count() },
                averageMs = if (calls == 0L) 0 else (timers.sumOf { it.totalTime(TimeUnit.MILLISECONDS) } / calls).toLong()
            )
        }.sortedWith(compareBy({ it.provider }, { it.operation }))

    private suspend fun <T : Any> rows(sql: String, today: LocalDate? = null, map: (Readable) -> T): List<T> =
        database.sql(sql).let { if (today == null) it else it.bind("today", today) }.map(map).all().collectList().awaitSingle()

    private fun Readable.number(name: String): Long = get(name, Long::class.javaObjectType)!!
    private fun Readable.text(name: String): String? = get(name, String::class.java)
}
