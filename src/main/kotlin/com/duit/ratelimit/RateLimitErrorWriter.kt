package com.duit.ratelimit

import com.duit.common.ApiError
import com.duit.common.ErrorCode
import com.duit.common.ErrorDetail
import com.duit.common.RequestCorrelation
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Duration
import kotlin.math.ceil

@Component
class RateLimitErrorWriter(
    private val objectMapper: ObjectMapper
) {
    fun writeDenied(exchange: ServerWebExchange, exception: RateLimitDeniedException): Mono<Void> {
        val (code, message) = when (exception.kind) {
            LimitDenialKind.RATE ->
                ErrorCode.ERR_RATE_LIMIT_429 to "Too many requests. Please try again later."
            LimitDenialKind.QUOTA ->
                ErrorCode.ERR_QUOTA_EXCEEDED_429 to
                    "Your usage limit for this operation has been reached."
            LimitDenialKind.CONCURRENCY ->
                ErrorCode.ERR_CONCURRENCY_LIMIT_429 to "This operation is already in progress."
        }
        val decision = exception.decision
        val headers = exchange.response.headers
        headers.set(HttpHeaders.RETRY_AFTER, wholeSeconds(decision.retryAfter).toString())
        if (decision.effectiveLimit != Long.MAX_VALUE) {
            headers.set(RATE_LIMIT_LIMIT, decision.effectiveLimit.toString())
        }
        decision.remaining?.let { headers.set(RATE_LIMIT_REMAINING, it.coerceAtLeast(0).toString()) }
        decision.resetAt?.let { headers.set(RATE_LIMIT_RESET, it.epochSecond.toString()) }
        return write(exchange, HttpStatus.TOO_MANY_REQUESTS, code, message)
    }

    fun writeUnavailable(exchange: ServerWebExchange): Mono<Void> =
        write(
            exchange,
            HttpStatus.SERVICE_UNAVAILABLE,
            ErrorCode.ERR_RATE_LIMIT_SERVICE_503,
            "This service is temporarily unavailable. Please try again later."
        )

    private fun write(
        exchange: ServerWebExchange,
        status: HttpStatus,
        code: ErrorCode,
        message: String
    ): Mono<Void> {
        if (exchange.response.isCommitted) return Mono.empty()
        val requestId = RequestCorrelation.context(exchange).requestId
        val bytes = objectMapper.writeValueAsBytes(
            ApiError(ErrorDetail(code, message, requestId))
        )
        exchange.response.statusCode = status
        exchange.response.headers.contentType = MediaType.APPLICATION_JSON
        return exchange.response.writeWith(
            Mono.just(exchange.response.bufferFactory().wrap(bytes))
        )
    }

    companion object {
        const val RATE_LIMIT_LIMIT = "RateLimit-Limit"
        const val RATE_LIMIT_REMAINING = "RateLimit-Remaining"
        const val RATE_LIMIT_RESET = "RateLimit-Reset"

        fun wholeSeconds(duration: Duration): Long =
            if (duration.isZero || duration.isNegative) 1
            else ceil(duration.toMillis() / 1000.0).toLong().coerceAtLeast(1)
    }
}
