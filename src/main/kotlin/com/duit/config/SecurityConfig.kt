package com.duit.config

import com.duit.auth.JwtService
import com.duit.auth.AuthController
import com.duit.auth.AuthOriginValidationWebFilter
import com.duit.auth.RefreshCookieManager
import com.duit.auth.RefreshSessionProperties
import com.duit.auth.SessionSecurityMetrics
import com.duit.privacy.DeletionMarkerStore
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitErrorWriter
import com.duit.ratelimit.RateLimitProperties
import com.duit.ratelimit.RateLimitWebFilter
import kotlinx.coroutines.reactor.mono
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.ReactiveAuthenticationManager
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.SecurityWebFiltersOrder
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.authentication.AuthenticationWebFilter
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository
import org.springframework.security.web.server.csrf.CsrfException
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource
import reactor.core.publisher.Mono

@Configuration
@EnableWebFluxSecurity
class SecurityConfig(
    private val jwtService: JwtService,
    private val securityErrorWriter: SecurityErrorWriter,
    private val rateLimitProperties: RateLimitProperties,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver,
    private val rateLimitErrorWriter: RateLimitErrorWriter,
    private val refreshSessionProperties: RefreshSessionProperties,
    private val sessionSecurityMetrics: SessionSecurityMetrics,
    private val deletionMarkerStore: DeletionMarkerStore,
    @Value("\${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://localhost:5173}")
    corsAllowedOrigins: String
) {
    private val allowedCorsOrigins = parseAllowedOrigins(corsAllowedOrigins)

    @Bean
    fun securityWebFilterChain(http: ServerHttpSecurity): SecurityWebFilterChain {
        return http
            .csrf { csrf ->
                csrf.csrfTokenRepository(csrfTokenRepository())
                csrf.requireCsrfProtectionMatcher(refreshCsrfMatcher())
                csrf.accessDeniedHandler { exchange, _ ->
                    sessionSecurityMetrics.csrfDenied()
                    securityErrorWriter.writeCsrfDenied(exchange)
                }
            }
            .httpBasic { it.disable() }
            .formLogin { it.disable() }
            .logout { it.disable() }
            .cors { it.configurationSource(corsConfigurationSource()) }
            .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
            .authorizeExchange { exchanges ->
                exchanges
                    .pathMatchers("/auth/**").permitAll()
                    .pathMatchers(HttpMethod.GET, "/legal/documents/*").permitAll()
                    .pathMatchers("/gmail/callback").permitAll()
                    .pathMatchers("/drive/callback").permitAll()
                    .pathMatchers("/guest/bills/**").permitAll()
                    .pathMatchers("/guest/split-groups/**").permitAll()
                    .pathMatchers(
                        "/swagger-ui.html",
                        "/swagger-ui/**",
                        "/v3/api-docs/**",
                        "/webjars/**"
                    ).permitAll()
                    .pathMatchers("/api/ping").permitAll()
                exchanges
                    .pathMatchers("/actuator/health").permitAll()
                    .pathMatchers("/admin/**").hasRole("ADMIN")
                    .anyExchange().authenticated()
            }
            .exceptionHandling { ex ->
                ex.authenticationEntryPoint { exchange, _ ->
                    securityErrorWriter.writeUnauthorized(exchange)
                }
                ex.accessDeniedHandler { exchange, error ->
                    if (error is CsrfException) {
                        sessionSecurityMetrics.csrfDenied()
                        securityErrorWriter.writeCsrfDenied(exchange)
                    } else {
                        securityErrorWriter.writeForbidden(exchange)
                    }
                }
            }
            .addFilterBefore(authOriginValidationFilter(), SecurityWebFiltersOrder.CORS)
            .addFilterAt(jwtAuthenticationFilter(), SecurityWebFiltersOrder.AUTHENTICATION)
            // getPrincipal() is populated by the security-context exchange bridge.
            .addFilterAfter(rateLimitWebFilter(), SecurityWebFiltersOrder.SECURITY_CONTEXT_SERVER_WEB_EXCHANGE)
            .build()
    }

    private fun rateLimitWebFilter() = RateLimitWebFilter(
        properties = rateLimitProperties,
        coordinator = rateLimitCoordinator,
        clientIpResolver = clientIpResolver,
        errorWriter = rateLimitErrorWriter,
        refreshSessionProperties = refreshSessionProperties
    )

    private fun jwtAuthenticationFilter(): AuthenticationWebFilter {
        val authManager = ReactiveAuthenticationManager { auth ->
            val authenticated = UsernamePasswordAuthenticationToken(
                requireNotNull(auth.principal),
                auth.credentials,
                listOf(SimpleGrantedAuthority("ROLE_USER"))
            )
            authenticated.details = auth.details
            Mono.just(authenticated)
        }

        val filter = AuthenticationWebFilter(authManager)
        filter.setServerAuthenticationConverter(jwtAuthenticationConverter())
        return filter
    }

    private fun jwtAuthenticationConverter(): ServerAuthenticationConverter {
        return ServerAuthenticationConverter { exchange ->
            val authHeader = exchange.request.headers.getFirst("Authorization")
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                val token = authHeader.removePrefix("Bearer ").trim()
                try {
                    val validatedToken = jwtService.validateAccessToken(token)

                    mono { jwtService.isTokenBlocked(validatedToken) }
                        .onErrorReturn(true)
                        .flatMap { blocked ->
                            if (blocked) Mono.just(true)
                            else deletionMarkerStore.isMarked(validatedToken.userId)
                                .onErrorReturn(true)
                        }
                        .flatMap { unavailable ->
                            if (unavailable) Mono.empty()
                            else Mono.just(
                                UsernamePasswordAuthenticationToken(
                                    validatedToken.userId,
                                    token
                                ).apply {
                                    details = validatedToken
                                }
                            )
                        }
                } catch (e: Exception) {
                    Mono.empty()
                }
            } else {
                Mono.empty()
            }
        }
    }

    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource {
        val config = CorsConfiguration().apply {
            allowedOrigins = allowedCorsOrigins
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf(
                "Authorization",
                "Content-Type",
                "Accept",
                "Origin",
                "X-Requested-With",
                // iOS Safari lists User-Agent in preflights when it alters the UA; refusing it blocked every iPhone.
                "User-Agent",
                "X-Request-ID",
                "Idempotency-Key",
                "X-Participant-Token",
                "X-Member-Token",
                RefreshCookieManager.CSRF_HEADER_NAME,
                AuthController.REFRESH_REQUEST_ID_HEADER
            )
            exposedHeaders = listOf(
                "X-Request-ID",
                "Retry-After",
                "RateLimit-Limit",
                "RateLimit-Remaining",
                "RateLimit-Reset"
            )
            allowCredentials = true
            maxAge = 3600
        }
        val source = UrlBasedCorsConfigurationSource()
        source.registerCorsConfiguration("/**", config)
        return source
    }

    private fun csrfTokenRepository() =
        CookieServerCsrfTokenRepository().apply {
            setCookieName(RefreshCookieManager.CSRF_COOKIE_NAME)
            setHeaderName(RefreshCookieManager.CSRF_HEADER_NAME)
            setCookieCustomizer { cookie ->
                cookie
                    .httpOnly(true)
                    .secure(refreshSessionProperties.cookie.secure)
                    .path("/")
                    .sameSite(refreshSessionProperties.cookie.sameSite)
            }
        }

    private fun refreshCsrfMatcher(): ServerWebExchangeMatcher =
        ServerWebExchangeMatcher { exchange ->
            val method = exchange.request.method
            val path = exchange.request.path.value()
            if ((method == org.springframework.http.HttpMethod.POST && path in setOf(
                    "/auth/refresh",
                    "/auth/logout",
                    "/privacy/export",
                    "/privacy/delete-account"
                )) || (method == org.springframework.http.HttpMethod.DELETE && path == "/gmail/disconnect")) {
                ServerWebExchangeMatcher.MatchResult.match()
            } else {
                ServerWebExchangeMatcher.MatchResult.notMatch()
            }
        }

    private fun authOriginValidationFilter() = AuthOriginValidationWebFilter(
        refreshSessionProperties,
        securityErrorWriter,
        sessionSecurityMetrics
    )

    companion object {
        private val LOCAL_CORS_ORIGINS = listOf(
            "http://localhost:3000",
            "http://localhost:5173"
        )

        internal fun parseAllowedOrigins(rawOrigins: String): List<String> {
            val origins = rawOrigins
                .split(",")
                .map(String::trim)
                .filter(String::isNotBlank)
                .distinct()
                .ifEmpty { LOCAL_CORS_ORIGINS }

            require("*" !in origins) {
                "CORS_ALLOWED_ORIGINS must contain exact origins; wildcard origins are not allowed"
            }

            return origins
        }
    }
}
