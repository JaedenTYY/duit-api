package com.duit.auth

import com.duit.config.SecurityErrorWriter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.net.URI

class AuthOriginValidationWebFilter(
    properties: RefreshSessionProperties,
    private val errorWriter: SecurityErrorWriter,
    private val metrics: SessionSecurityMetrics
) : WebFilter {
    private val allowedOrigins = properties.allowedOrigins.map(::normalizeOrigin).toSet()

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        if (!requiresValidation(exchange)) return chain.filter(exchange)
        val suppliedOrigin = requestOrigin(exchange)
        if (suppliedOrigin == null || suppliedOrigin !in allowedOrigins) {
            metrics.originDenied()
            return errorWriter.writeOriginDenied(exchange)
        }
        return chain.filter(exchange)
    }

    private fun requiresValidation(exchange: ServerWebExchange): Boolean =
        exchange.request.path.value().let { path ->
            (exchange.request.method == HttpMethod.POST && path in PROTECTED_POST_PATHS) ||
                (exchange.request.method == HttpMethod.DELETE && path in PROTECTED_DELETE_PATHS)
        }

    private fun requestOrigin(exchange: ServerWebExchange): String? {
        exchange.request.headers.getFirst(HttpHeaders.ORIGIN)
            ?.let { return parseOrigin(it) }
        val referer = exchange.request.headers.getFirst(HttpHeaders.REFERER) ?: return null
        return parseOrigin(referer)
    }

    private fun parseOrigin(value: String): String? =
        try {
            normalizeOrigin(value)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun normalizeOrigin(value: String): String {
        require(value.length <= MAXIMUM_HEADER_LENGTH)
        val uri = URI(value)
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank())
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return "${uri.scheme.lowercase()}://${uri.host.lowercase()}$port"
    }

    companion object {
        private const val MAXIMUM_HEADER_LENGTH = 512
        private val PROTECTED_POST_PATHS = setOf(
            "/auth/refresh",
            "/auth/logout",
            "/privacy/export",
            "/privacy/delete-account"
        )
        private val PROTECTED_DELETE_PATHS = setOf("/gmail/disconnect")
    }
}
