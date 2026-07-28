package com.duit.config

import com.duit.auth.JwtService
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitErrorWriter
import com.duit.ratelimit.RateLimitProperties
import com.duit.ratelimit.RateLimitWebFilter
import kotlinx.coroutines.reactor.mono
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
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
    @Value("\${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://localhost:5173}")
    corsAllowedOrigins: String,
    environment: Environment
) {
    private val allowedCorsOrigins = parseAllowedOrigins(corsAllowedOrigins)
    private val demoEnabled = environment.acceptsProfiles(Profiles.of("dev", "demo"))

    @Bean
    fun securityWebFilterChain(http: ServerHttpSecurity): SecurityWebFilterChain {
        return http
            .csrf { it.disable() }
            .httpBasic { it.disable() }
            .formLogin { it.disable() }
            .logout { it.disable() }
            .cors { it.configurationSource(corsConfigurationSource()) }
            .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
            .authorizeExchange { exchanges ->
                exchanges
                    .pathMatchers("/auth/**").permitAll()
                    .pathMatchers("/gmail/callback").permitAll()
                    .pathMatchers("/guest/bills/**").permitAll()
                    .pathMatchers(
                        "/swagger-ui.html",
                        "/swagger-ui/**",
                        "/v3/api-docs/**",
                        "/webjars/**"
                    ).permitAll()
                    .pathMatchers("/api/ping").permitAll()
                if (demoEnabled) {
                    exchanges.pathMatchers("/api/demo/**").permitAll()
                }
                exchanges
                    .pathMatchers("/actuator/health").permitAll()
                    .pathMatchers("/admin/**").hasRole("ADMIN")
                    .anyExchange().authenticated()
            }
            .exceptionHandling { ex ->
                ex.authenticationEntryPoint { exchange, _ ->
                    securityErrorWriter.writeUnauthorized(exchange)
                }
                ex.accessDeniedHandler { exchange, _ ->
                    securityErrorWriter.writeForbidden(exchange)
                }
            }
            .addFilterAt(jwtAuthenticationFilter(), SecurityWebFiltersOrder.AUTHENTICATION)
            .addFilterAfter(rateLimitWebFilter(), SecurityWebFiltersOrder.AUTHENTICATION)
            .build()
    }

    private fun rateLimitWebFilter() = RateLimitWebFilter(
        properties = rateLimitProperties,
        coordinator = rateLimitCoordinator,
        clientIpResolver = clientIpResolver,
        errorWriter = rateLimitErrorWriter
    )

    private fun jwtAuthenticationFilter(): AuthenticationWebFilter {
        val authManager = ReactiveAuthenticationManager { auth ->
            val authenticated = UsernamePasswordAuthenticationToken(
                auth.principal,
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

                    mono { jwtService.isTokenBlocked(validatedToken.jti) }
                        .onErrorReturn(true)
                        .flatMap { blocked ->
                            if (blocked) Mono.empty()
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
                "X-Request-ID"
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
