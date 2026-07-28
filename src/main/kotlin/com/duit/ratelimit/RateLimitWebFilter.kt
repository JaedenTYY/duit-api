package com.duit.ratelimit

import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.security.core.Authentication
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.UUID

class RateLimitWebFilter(
    private val properties: RateLimitProperties,
    private val coordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver,
    private val errorWriter: RateLimitErrorWriter
) : WebFilter {
    private val logger = LoggerFactory.getLogger(javaClass)

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        if (!properties.enabled || isExempt(exchange)) return chain.filter(exchange)
        return policyFor(exchange)
            .flatMap { selection ->
                if (selection === PolicySelection.NONE) chain.filter(exchange)
                else coordinator.check(selection.policy, selection.subject)
                    .flatMap { decision ->
                        if (decision.allowed) {
                            applyInformationalHeaders(exchange, decision)
                            chain.filter(exchange)
                        } else {
                            logDecision(exchange, selection.policy, "denied", decision.retryAfter.seconds)
                            errorWriter.writeDenied(
                                exchange,
                                RateLimitDeniedException(LimitDenialKind.RATE, decision)
                            )
                        }
                    }
                    .onErrorResume(RateLimitServiceUnavailableException::class.java) {
                        logDecision(exchange, selection.policy, "unavailable", null)
                        errorWriter.writeUnavailable(exchange)
                    }
            }
    }

    private fun policyFor(exchange: ServerWebExchange): Mono<PolicySelection> {
        val request = exchange.request
        val path = request.path.value()
        val method = request.method
        val ip = clientIpResolver.resolve(exchange)

        if (method == HttpMethod.POST && path == "/auth/login") {
            return Mono.just(PolicySelection(LOGIN_IP, RateLimitSubject("ip", ip)))
        }
        if (method == HttpMethod.POST && path == "/auth/register") {
            return Mono.just(PolicySelection(REGISTER_IP, RateLimitSubject("ip", ip)))
        }
        if (path.startsWith("/guest/bills/")) {
            val shareToken = path.removePrefix("/guest/bills/").substringBefore('/')
            val policy = if (method == HttpMethod.GET) GUEST_READ else GUEST_WRITE
            return Mono.just(
                PolicySelection(
                    policy,
                    RateLimitSubject("guest-token-and-ip", "$shareToken|$ip")
                )
            )
        }
        if (isSpecialized(path, method)) return Mono.just(PolicySelection.NONE)

        return exchange.getPrincipal<Authentication>()
            .mapNotNull { authentication ->
                (authentication.principal as? UUID)?.let {
                    PolicySelection(
                        AUTHENTICATED_FALLBACK,
                        RateLimitSubject("user", it.toString())
                    )
                }
            }
            .defaultIfEmpty(PolicySelection.NONE)
    }

    private fun isExempt(exchange: ServerWebExchange): Boolean {
        if (exchange.request.method == HttpMethod.OPTIONS) return true
        val path = exchange.request.path.value()
        return path == "/actuator/health" ||
            path == "/api/ping" ||
            path.startsWith("/swagger-ui") ||
            path.startsWith("/v3/api-docs") ||
            path.startsWith("/webjars/")
    }

    private fun isSpecialized(path: String, method: HttpMethod?): Boolean =
        (method == HttpMethod.POST && path in setOf(
            "/receipt/upload",
            "/statements/upload",
            "/insights/generate",
            "/gmail/sync",
            "/bills/from-receipt"
        )) ||
            (method == HttpMethod.GET && path == "/merchants/categorise")

    private fun applyInformationalHeaders(
        exchange: ServerWebExchange,
        decision: RateLimitDecision
    ) {
        if (decision.effectiveLimit == Long.MAX_VALUE) return
        exchange.response.headers.set(
            RateLimitErrorWriter.RATE_LIMIT_LIMIT,
            decision.effectiveLimit.toString()
        )
        decision.remaining?.let {
            exchange.response.headers.set(
                RateLimitErrorWriter.RATE_LIMIT_REMAINING,
                it.coerceAtLeast(0).toString()
            )
        }
        decision.resetAt?.let {
            exchange.response.headers.set(
                RateLimitErrorWriter.RATE_LIMIT_RESET,
                it.epochSecond.toString()
            )
        }
    }

    private fun logDecision(
        exchange: ServerWebExchange,
        policy: String,
        decision: String,
        retryAfterSeconds: Long?
    ) {
        logger.warn(
            "requestId={} route={} policy={} decision={} retryAfterSeconds={}",
            exchange.response.headers.getFirst("X-Request-ID"),
            normalizedPath(exchange.request.path.value()),
            policy,
            decision,
            retryAfterSeconds
        )
    }

    private fun normalizedPath(path: String): String {
        val segments = path.split('/').mapIndexed { index, segment ->
            when {
                index == 3 && path.startsWith("/guest/bills/") -> "{shareToken}"
                UUID_PATTERN.matches(segment) -> "{id}"
                else -> segment
            }
        }
        return segments.joinToString("/")
    }

    private data class PolicySelection(
        val policy: String,
        val subject: RateLimitSubject
    ) {
        companion object {
            val NONE = PolicySelection("", RateLimitSubject("none", "none"))
        }
    }

    companion object {
        const val LOGIN_IP = "auth-login-ip"
        const val LOGIN_IDENTITY = "auth-login-identity"
        const val REGISTER_IP = "auth-register-ip"
        const val REGISTER_IDENTITY = "auth-register-identity"
        const val RECEIPT_PROCESSING = "receipt-processing"
        const val STATEMENT_PROCESSING = "statement-processing"
        const val INSIGHT_GENERATION = "insight-generation"
        const val GMAIL_SYNC = "gmail-sync"
        const val MERCHANT_SEMANTIC = "merchant-semantic"
        const val GUEST_READ = "guest-read"
        const val GUEST_WRITE = "guest-write"
        const val AUTHENTICATED_FALLBACK = "authenticated-fallback"
        private val UUID_PATTERN =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
