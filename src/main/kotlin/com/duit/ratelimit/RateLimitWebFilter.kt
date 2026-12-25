package com.duit.ratelimit

import com.duit.auth.RefreshSessionProperties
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
    private val errorWriter: RateLimitErrorWriter,
    private val refreshSessionProperties: RefreshSessionProperties
) : WebFilter {
    private val logger = LoggerFactory.getLogger(javaClass)

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        if (!properties.enabled || isExempt(exchange)) return chain.filter(exchange)
        return policyFor(exchange)
            .flatMap { selections ->
                if (selections.isEmpty()) {
                    chain.filter(exchange)
                } else {
                    val decisionPublisher = if (selections.size == 1) {
                        val selection = selections.single()
                        coordinator.check(selection.policy, selection.subject)
                    } else {
                        coordinator.checkAll(
                            selections.map { RateLimitCheck(it.policy, it.subject) }
                        )
                    }
                    decisionPublisher
                    .flatMap { decision ->
                        if (decision.allowed) {
                            selections.filter { it.recordPermit }.forEach { selection ->
                                coordinator.recordConsumedPermit(
                                    exchange,
                                    ConsumedRateLimitPermit(selection.policy, selection.subject)
                                )
                            }
                            if (selections.size == 1) {
                                applyInformationalHeaders(exchange, decision)
                            }
                            chain.filter(exchange)
                        } else {
                            logDecision(
                                exchange,
                                selections.joinToString("+") { it.policy },
                                "denied",
                                RateLimitErrorWriter.wholeSeconds(decision.retryAfter)
                            )
                            errorWriter.writeDenied(
                                exchange,
                                RateLimitDeniedException(LimitDenialKind.RATE, decision)
                            )
                        }
                    }
                    .onErrorResume(RateLimitServiceUnavailableException::class.java) {
                        logDecision(
                            exchange,
                            selections.joinToString("+") { it.policy },
                            "unavailable",
                            null
                        )
                        errorWriter.writeUnavailable(exchange)
                    }
                }
            }
    }

    private fun policyFor(exchange: ServerWebExchange): Mono<List<PolicySelection>> {
        val request = exchange.request
        val path = request.path.value()
        val method = request.method
        val ip = clientIpResolver.resolve(exchange)

        if (method == HttpMethod.POST && path == "/auth/login") {
            return Mono.just(
                listOf(
                    PolicySelection(
                        RateLimitPolicyNames.LOGIN_IP,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    )
                )
            )
        }
        if (method == HttpMethod.POST && path == "/auth/register") {
            return Mono.just(
                listOf(
                    PolicySelection(
                        RateLimitPolicyNames.REGISTER_IP,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    )
                )
            )
        }
        if (method == HttpMethod.POST && (path.startsWith("/auth/password-reset/") || path.startsWith("/auth/email-confirmation/"))) {
            return Mono.just(
                listOf(
                    PolicySelection(
                        RateLimitPolicyNames.PASSWORD_RESET_IP,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    )
                )
            )
        }
        if (method == HttpMethod.POST && path == "/auth/refresh") {
            val refreshToken = request.cookies
                .getFirst(refreshSessionProperties.cookie.name)
                ?.value
                .orEmpty()
                .ifBlank { "missing" }
            return Mono.just(
                listOf(
                    PolicySelection(
                        RateLimitPolicyNames.REFRESH_IP,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    ),
                    PolicySelection(
                        RateLimitPolicyNames.REFRESH_SESSION,
                        RateLimitSubject(RateLimitSubjectTypes.REFRESH_SESSION, refreshToken)
                    )
                )
            )
        }
        if (method == HttpMethod.POST && path == "/auth/logout") {
            return Mono.just(
                listOf(
                    PolicySelection(
                        RateLimitPolicyNames.LOGOUT_IP,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    )
                )
            )
        }
        if (method == HttpMethod.POST && path == "/privacy/export") {
            return authenticatedSelection(
                exchange,
                RateLimitPolicyNames.PRIVACY_EXPORT_USER,
                recordPermit = true
            )
        }
        if (method == HttpMethod.POST && path == "/privacy/delete-account") {
            return exchange.getPrincipal<Authentication>()
                .mapNotNull { authentication ->
                    (authentication.principal as? UUID)?.let { userId ->
                        listOf(
                            PolicySelection(
                                RateLimitPolicyNames.PRIVACY_DELETE_USER_IP,
                                RateLimitSubject(
                                    RateLimitSubjectTypes.USER_AND_RESOURCE,
                                    "${userId.toString().lowercase()}|$ip"
                                ),
                                recordPermit = true
                            )
                        )
                    }
                }
                .defaultIfEmpty(emptyList())
        }
        if (method == HttpMethod.DELETE && path == "/gmail/disconnect") {
            return authenticatedSelection(
                exchange,
                RateLimitPolicyNames.GMAIL_DISCONNECT_USER,
                recordPermit = false
            )
        }
        val guestPrefix = GUEST_PREFIXES.firstOrNull { path.startsWith(it) }
        if (guestPrefix != null) {
            val shareToken = path.removePrefix(guestPrefix).substringBefore('/')
            val policies = if (method == HttpMethod.GET) {
                RateLimitPolicyNames.GUEST_READ_IP to RateLimitPolicyNames.GUEST_READ_TOKEN_IP
            } else {
                RateLimitPolicyNames.GUEST_WRITE_IP to RateLimitPolicyNames.GUEST_WRITE_TOKEN_IP
            }
            return Mono.just(
                listOf(
                    PolicySelection(
                        policies.first,
                        RateLimitSubject(RateLimitSubjectTypes.IP, ip)
                    ),
                    PolicySelection(
                        policies.second,
                        RateLimitSubject(
                            RateLimitSubjectTypes.GUEST_TOKEN_AND_IP,
                            "$shareToken|$ip"
                        )
                    )
                )
            )
        }
        specializedUploadPolicy(path, method)?.let { policy ->
            return authenticatedSelection(exchange, policy, recordPermit = true)
        }
        if (isSpecialized(path, method)) return Mono.just(PolicySelection.NONE)

        return exchange.getPrincipal<Authentication>()
            .mapNotNull { authentication ->
                (authentication.principal as? UUID)?.let {
                    listOf(
                        PolicySelection(
                            RateLimitPolicyNames.AUTHENTICATED_FALLBACK,
                            RateLimitSubject(RateLimitSubjectTypes.USER, it.toString())
                        )
                    )
                }
            }
            .defaultIfEmpty(emptyList())
    }

    private fun authenticatedSelection(
        exchange: ServerWebExchange,
        policy: String,
        recordPermit: Boolean
    ): Mono<List<PolicySelection>> =
        exchange.getPrincipal<Authentication>()
            .mapNotNull { authentication ->
                (authentication.principal as? UUID)?.let { userId ->
                    listOf(
                        PolicySelection(
                            policy,
                            RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString()),
                            recordPermit
                        )
                    )
                }
            }
            .defaultIfEmpty(emptyList())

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
            "/insights/generate",
            "/gmail/sync",
            "/privacy/export",
            "/privacy/delete-account"
        )) ||
            (method == HttpMethod.DELETE && path == "/gmail/disconnect") ||
            (method == HttpMethod.GET && path == "/merchants/categorise")

    private fun specializedUploadPolicy(path: String, method: HttpMethod?): String? {
        if (method != HttpMethod.POST) return null
        return when (path) {
            "/receipt/upload", "/bills/from-receipt" -> RateLimitPolicyNames.RECEIPT_PROCESSING
            "/statements/upload" -> RateLimitPolicyNames.STATEMENT_PROCESSING
            else -> null
        }
    }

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
                index == 3 && GUEST_PREFIXES.any { path.startsWith(it) } -> "{shareToken}"
                UUID_PATTERN.matches(segment) -> "{id}"
                else -> segment
            }
        }
        return segments.joinToString("/")
    }

    private data class PolicySelection(
        val policy: String,
        val subject: RateLimitSubject,
        val recordPermit: Boolean = false
    ) {
        companion object {
            val NONE = emptyList<PolicySelection>()
        }
    }

    companion object {
        private val GUEST_PREFIXES = listOf("/guest/bills/", "/guest/split-groups/")
        private val UUID_PATTERN =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
