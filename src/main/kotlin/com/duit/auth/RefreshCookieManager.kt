package com.duit.auth

import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import java.time.Clock
import java.time.Duration

@Component
class RefreshCookieManager(
    private val properties: RefreshSessionProperties,
    private val clock: Clock
) {
    fun read(exchange: ServerWebExchange): String? =
        exchange.request.cookies.getFirst(properties.cookie.name)?.value

    fun write(exchange: ServerWebExchange, session: RefreshSessionResult) {
        val maxAge = Duration.between(clock.instant(), session.refreshExpiresAt)
            .coerceAtLeast(Duration.ZERO)
        exchange.response.addCookie(
            cookie(session.refreshToken, maxAge)
        )
    }

    fun clear(exchange: ServerWebExchange) {
        exchange.response.addCookie(cookie("", Duration.ZERO))
        exchange.response.addCookie(
            ResponseCookie.from(CSRF_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(properties.cookie.secure)
                .path("/")
                .sameSite(properties.cookie.sameSite)
                .maxAge(Duration.ZERO)
                .build()
        )
    }

    private fun cookie(value: String, maxAge: Duration): ResponseCookie =
        ResponseCookie.from(properties.cookie.name, value)
            .httpOnly(true)
            .secure(properties.cookie.secure)
            .path(properties.cookie.path)
            .sameSite(properties.cookie.sameSite)
            .maxAge(maxAge)
            .build()

    companion object {
        const val CSRF_COOKIE_NAME = "XSRF-TOKEN"
        const val CSRF_HEADER_NAME = "X-XSRF-TOKEN"
    }
}
