package com.duit.config

import com.duit.auth.JwtService
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitErrorWriter
import com.duit.ratelimit.RateLimitProperties

class SecurityConfigTest {

    @Test
    fun `configured CORS origins are trimmed deduplicated and applied exactly`() {
        val securityConfig = SecurityConfig(
            jwtService = mockk<JwtService>(),
            securityErrorWriter = SecurityErrorWriter(mockk<ObjectMapper>()),
            rateLimitProperties = RateLimitProperties(),
            rateLimitCoordinator = mockk<RateLimitCoordinator>(),
            clientIpResolver = mockk<ClientIpResolver>(),
            rateLimitErrorWriter = mockk<RateLimitErrorWriter>(),
            corsAllowedOrigins = " https://one.example ,https://two.example, ,https://one.example ",
            environment = MockEnvironment().withProperty("spring.profiles.active", "prod")
        )

        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/transactions").build())
        val cors = securityConfig.corsConfigurationSource().getCorsConfiguration(exchange)

        assertThat(cors).isNotNull
        assertThat(cors!!.allowedOrigins).containsExactly(
            "https://one.example",
            "https://two.example"
        )
        assertThat(cors.allowedOrigins).doesNotContain("*")
        assertThat(cors.allowedMethods).containsExactly(
            "GET",
            "POST",
            "PUT",
            "PATCH",
            "DELETE",
            "OPTIONS"
        )
        assertThat(cors.allowedHeaders).contains("Authorization")
        assertThat(cors.allowedHeaders).contains("X-Request-ID")
        assertThat(cors.exposedHeaders).contains("X-Request-ID")
        assertThat(cors.exposedHeaders).contains("Retry-After")
        assertThat(cors.allowCredentials).isTrue()
    }

    @Test
    fun `blank CORS configuration preserves local development origins`() {
        assertThat(SecurityConfig.parseAllowedOrigins(" , "))
            .containsExactly("http://localhost:3000", "http://localhost:5173")
    }

    @Test
    fun `wildcard CORS origin is rejected`() {
        assertThatIllegalArgumentException()
            .isThrownBy { SecurityConfig.parseAllowedOrigins("*") }
            .withMessageContaining("exact origins")
    }
}
