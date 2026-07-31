package com.duit.config

import com.duit.common.ApiError
import com.duit.common.ErrorCode
import com.duit.common.ErrorDetail
import com.duit.common.RequestCorrelation
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@Component
class SecurityErrorWriter(
    private val objectMapper: ObjectMapper
) {
    fun writeUnauthorized(exchange: ServerWebExchange): Mono<Void> =
        write(
            exchange = exchange,
            status = HttpStatus.UNAUTHORIZED,
            code = ErrorCode.ERR_AUTH_001,
            message = "Authentication required"
        )

    fun writeForbidden(exchange: ServerWebExchange): Mono<Void> =
        write(
            exchange = exchange,
            status = HttpStatus.FORBIDDEN,
            code = ErrorCode.ERR_AUTH_003,
            message = "Access denied"
        )

    fun writeCsrfDenied(exchange: ServerWebExchange): Mono<Void> =
        write(
            exchange = exchange,
            status = HttpStatus.FORBIDDEN,
            code = ErrorCode.ERR_AUTH_CSRF_403,
            message = "Request could not be verified"
        )

    fun writeOriginDenied(exchange: ServerWebExchange): Mono<Void> =
        write(
            exchange = exchange,
            status = HttpStatus.FORBIDDEN,
            code = ErrorCode.ERR_AUTH_ORIGIN_403,
            message = "Request origin is not allowed"
        )

    private fun write(
        exchange: ServerWebExchange,
        status: HttpStatus,
        code: ErrorCode,
        message: String
    ): Mono<Void> {
        val requestId = RequestCorrelation.context(exchange).requestId
        val body = ApiError(
            error = ErrorDetail(
                code = code,
                message = message,
                requestId = requestId
            )
        )
        val bytes = objectMapper.writeValueAsBytes(body)
        exchange.response.statusCode = status
        exchange.response.headers.contentType = MediaType.APPLICATION_JSON
        return exchange.response.writeWith(
            Mono.just(exchange.response.bufferFactory().wrap(bytes))
        )
    }
}
