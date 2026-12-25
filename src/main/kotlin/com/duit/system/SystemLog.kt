package com.duit.system

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.AppenderBase
import com.duit.common.CompletedRequest
import com.duit.common.RequestCorrelationWebFilter
import com.duit.common.RequestObserver
import com.duit.ratelimit.RateLimitWebFilter
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

internal data class RequestKey(val day: LocalDate, val method: String, val route: String, val status: Int)

internal data class RequestTotal(val requests: Long, val totalMs: Long) {
    operator fun plus(other: RequestTotal) = RequestTotal(requests + other.requests, totalMs + other.totalMs)
}

internal data class RecordedError(
    val occurredAt: Instant,
    val source: String,
    val status: Int? = null,
    val message: String? = null,
    val errorType: String? = null,
    val location: String? = null,
    val requestId: UUID? = null
)

/**
 * Counts requests and keeps errors for the owner's dashboard, and writes them to the database once a minute.
 * It keeps an error's class and code line but never its text, because that text can quote what a person typed.
 */
@Component
class SystemLog(
    private val database: DatabaseClient,
    private val transactions: TransactionalOperator,
    private val clock: Clock
) : RequestObserver {
    private val logger = LoggerFactory.getLogger(javaClass)
    internal val totals = ConcurrentHashMap<RequestKey, RequestTotal>()

    // shortcut: more than this many errors in one minute are dropped, raise it if a burst ever hides the first cause.
    internal val errors = LinkedBlockingQueue<RecordedError>(500)
    private val appender = ErrorAppender().apply {
        context = LoggerFactory.getILoggerFactory() as LoggerContext
        start()
    }

    init {
        rootLogger().addAppender(appender)
    }

    override fun completed(request: CompletedRequest) {
        // Anyone can send any word as a method, so only real ones are kept. Health checks and browser pre-checks aren't use.
        val method = request.method.takeIf { it in METHODS } ?: "OTHER"
        if (method == "OPTIONS" || request.route.startsWith("/actuator")) return
        // A live-update connection stays open for minutes, which would make its route look slow.
        // The owner's page asks every minute, which would make a quiet day look busy.
        if (request.status >= 500 || !request.streaming && !request.route.startsWith("/system/")) {
            val key = RequestKey(LocalDate.ofInstant(request.completedAt, ZONE), method, request.route.take(200), request.status)
            totals.merge(key, RequestTotal(1, request.durationMs), RequestTotal::plus)
        }
        if (request.status >= 500) {
            errors.offer(
                RecordedError(
                    request.completedAt, "$method ${request.route.take(200)}", request.status,
                    errorType = request.failure?.let(::typeOf), location = request.failure?.let(::locationOf), requestId = request.requestId
                )
            )
        }
    }

    @Scheduled(fixedDelayString = "\${app.system.save-interval:1m}")
    fun save() {
        saveOnce().subscribe()
    }

    internal fun saveOnce(): Mono<Void> = Mono.defer {
        val counts = totals.keys.mapNotNull { key -> totals.remove(key)?.let { key to it } }
        val failures = mutableListOf<RecordedError>().also(errors::drainTo)
        Flux.concat(
            Flux.fromIterable(counts).concatMap { (key, total) -> add(key, total) },
            Flux.fromIterable(failures).concatMap(::add),
            forget("system_request_counts WHERE day < CURRENT_DATE - $COUNT_DAYS"),
            forget("system_errors WHERE occurred_at < NOW() - INTERVAL '$ERROR_DAYS days'")
        ).then().`as`(transactions::transactional).onErrorResume {
            // All or nothing was saved, so everything goes back for the next minute.
            counts.forEach { (key, total) -> totals.merge(key, total, RequestTotal::plus) }
            failures.forEach(errors::offer)
            logger.warn("System statistics could not be saved")
            Mono.empty()
        }
    }

    /** The last minute would be lost on every restart. This runs on the shutdown thread, never on a request's. */
    @PreDestroy
    fun close() {
        rootLogger().detachAppender(appender)
        saveOnce().timeout(Duration.ofSeconds(3)).onErrorComplete().block()
    }

    private fun add(key: RequestKey, total: RequestTotal) = database.sql(
        """
        INSERT INTO system_request_counts AS saved (day, method, route, status, requests, total_ms)
        VALUES (:day, :method, :route, :status, :requests, :totalMs)
        ON CONFLICT (day, method, route, status) DO UPDATE
        SET requests = saved.requests + EXCLUDED.requests, total_ms = saved.total_ms + EXCLUDED.total_ms
        """
    ).bind("day", key.day).bind("method", key.method).bind("route", key.route).bind("status", key.status)
        .bind("requests", total.requests).bind("totalMs", total.totalMs).fetch().rowsUpdated()

    private fun add(error: RecordedError) = database.sql(
        """
        INSERT INTO system_errors (occurred_at, source, status, message, error_type, location, request_id)
        VALUES (:occurredAt, :source, :status, :message, :errorType, :location, :requestId)
        """
    ).bind("occurredAt", error.occurredAt).bind("source", error.source.take(220))
        .bindNullable("status", error.status).bindNullable("message", error.message?.take(300))
        .bindNullable("errorType", error.errorType?.take(200)).bindNullable("location", error.location?.take(200))
        .bindNullable("requestId", error.requestId).fetch().rowsUpdated()

    private fun forget(rows: String) = database.sql("DELETE FROM $rows").fetch().rowsUpdated()

    private fun rootLogger() = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

    /** Failures nobody is waiting for, such as an email that wasn't sent, only ever reach the log. */
    private inner class ErrorAppender : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            val ours = event.loggerName.startsWith("com.duit.")
            if (event.loggerName in COUNTED_AS_REQUESTS || !event.level.isGreaterOrEqual(if (ours) Level.WARN else Level.ERROR)) return
            val error = (event.throwableProxy as? ThrowableProxy)?.throwable
            errors.offer(
                RecordedError(
                    clock.instant(), event.loggerName.substringAfterLast('.'),
                    // The fixed wording only, never the values put into it. Libraries fill theirs in first, so that is left out.
                    message = if (ours) event.message?.replace(PLACEHOLDERS, "…") else null,
                    errorType = error?.let(::typeOf), location = error?.let(::locationOf)
                )
            )
        }
    }

    companion object {
        const val COUNT_DAYS = 90
        const val ERROR_DAYS = 30
        val ZONE: ZoneId = ZoneId.of("Asia/Kuala_Lumpur")
        private val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        private val PLACEHOLDERS = Regex("\\{}(: \\{})*")
        private val COUNTED_AS_REQUESTS = setOf(RequestCorrelationWebFilter::class.java.name, RateLimitWebFilter::class.java.name)

        private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(10).toList()

        internal fun typeOf(error: Throwable): String =
            causes(error).let { listOf(it.first(), it.last()) }.map { it.javaClass.name.substringAfterLast('.') }.distinct().joinToString(": ")

        internal fun locationOf(error: Throwable): String? =
            causes(error).asReversed().firstNotNullOfOrNull { cause -> cause.stackTrace.firstOrNull { it.className.startsWith("com.duit.") } }
                ?.let { "${it.fileName}:${it.lineNumber}" }
    }
}

private inline fun <reified T : Any> DatabaseClient.GenericExecuteSpec.bindNullable(name: String, value: T?) =
    if (value == null) bindNull(name, T::class.javaObjectType) else bind(name, value)
