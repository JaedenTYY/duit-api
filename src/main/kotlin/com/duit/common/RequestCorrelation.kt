package com.duit.common

import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class RequestContext(
    val requestId: UUID,
    val startedAt: Instant
)

object RequestCorrelation {
    const val HEADER_NAME = "X-Request-ID"
    const val CONTEXT_ATTRIBUTE = "com.duit.request-context"
    const val FAILURE_ATTRIBUTE = "com.duit.request-failure"
    const val REACTOR_CONTEXT_KEY = "com.duit.request-context"

    fun context(exchange: ServerWebExchange): RequestContext =
        requireNotNull(exchange.getAttribute<RequestContext>(CONTEXT_ATTRIBUTE)) {
            "Request correlation context is unavailable"
        }

    internal fun parseOrGenerate(rawValue: String?): UUID {
        if (rawValue == null || rawValue.length != UUID_STRING_LENGTH) return UUID.randomUUID()
        val parsed = try {
            UUID.fromString(rawValue)
        } catch (_: IllegalArgumentException) {
            return UUID.randomUUID()
        }
        return if (
            parsed != NIL_UUID &&
            parsed.variant() == RFC_UUID_VARIANT &&
            parsed.toString().equals(rawValue, ignoreCase = true)
        ) {
            parsed
        } else {
            UUID.randomUUID()
        }
    }

    private const val UUID_STRING_LENGTH = 36
    private const val RFC_UUID_VARIANT = 2
    private val NIL_UUID = UUID(0, 0)
}

data class CompletedRequest(
    val requestId: UUID,
    val completedAt: Instant,
    val method: String,
    /** The pattern, such as /bills/{id}, never the address that was opened. */
    val route: String,
    val status: Int,
    val durationMs: Long,
    val streaming: Boolean,
    val failure: Throwable?
)

/** Told about every finished request, but not whose it was. */
fun interface RequestObserver {
    fun completed(request: CompletedRequest)
}

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestCorrelationWebFilter(
    private val clock: Clock,
    private val observers: List<RequestObserver> = emptyList()
) : WebFilter {
    private val logger = LoggerFactory.getLogger(RequestCorrelationWebFilter::class.java)

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val requestId = RequestCorrelation.parseOrGenerate(
            exchange.request.headers.getFirst(RequestCorrelation.HEADER_NAME)
        )
        val context = RequestContext(requestId = requestId, startedAt = clock.instant())
        val correlatedRequest = exchange.request.mutate()
            .headers { headers ->
                headers.remove(RequestCorrelation.HEADER_NAME)
                headers.add(RequestCorrelation.HEADER_NAME, requestId.toString())
            }
            .build()
        val correlatedExchange = exchange.mutate().request(correlatedRequest).build()
        correlatedExchange.attributes[RequestCorrelation.CONTEXT_ATTRIBUTE] = context
        correlatedExchange.response.headers.set(RequestCorrelation.HEADER_NAME, requestId.toString())

        return chain.filter(correlatedExchange)
            .doOnError { error ->
                correlatedExchange.attributes.putIfAbsent(RequestCorrelation.FAILURE_ATTRIBUTE, error)
            }
            .doFinally { signal ->
                logCompletion(correlatedExchange, context, signal)
            }
            .contextWrite { reactorContext ->
                reactorContext.put(RequestCorrelation.REACTOR_CONTEXT_KEY, context)
            }
    }

    private fun logCompletion(
        exchange: ServerWebExchange,
        context: RequestContext,
        signal: SignalType
    ) {
        val failure = exchange.getAttribute<Throwable>(RequestCorrelation.FAILURE_ATTRIBUTE)
        val status = exchange.response.statusCode?.value()
            ?: when {
                failure != null -> HttpStatus.INTERNAL_SERVER_ERROR.value()
                signal == SignalType.CANCEL -> CLIENT_CLOSED_REQUEST
                else -> HttpStatus.OK.value()
            }
        val completedAt = clock.instant()
        val durationMs = Duration.between(context.startedAt, completedAt).toMillis().coerceAtLeast(0)
        val route = exchange.getAttribute<Any>(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString()
            ?: UNMATCHED_ROUTE
        val streaming = exchange.response.headers.contentType?.isCompatibleWith(MediaType.TEXT_EVENT_STREAM) == true
        val request = CompletedRequest(
            context.requestId, completedAt, exchange.request.method.name(), route, status, durationMs, streaming, failure
        )
        observers.forEach { it.completed(request) }
        val message = "request completed requestId={} method={} route={} status={} durationMs={}"

        MDC.putCloseable("requestId", context.requestId.toString()).use {
            when {
                status >= 500 -> logger.error(
                    message,
                    context.requestId,
                    exchange.request.method,
                    route,
                    status,
                    durationMs,
                    failure
                )
                status >= 400 -> logger.warn(
                    message,
                    context.requestId,
                    exchange.request.method,
                    route,
                    status,
                    durationMs
                )
                else -> logger.info(
                    message,
                    context.requestId,
                    exchange.request.method,
                    route,
                    status,
                    durationMs
                )
            }
        }
    }

    companion object {
        private const val CLIENT_CLOSED_REQUEST = 499
        private const val UNMATCHED_ROUTE = "<unmatched>"
    }
}
