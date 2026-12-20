package com.duit.config

import com.duit.auth.JwtService
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitErrorWriter
import com.duit.ratelimit.RateLimitProperties
import com.duit.auth.RefreshSessionProperties
import com.duit.auth.RefreshCookieProperties
import com.duit.auth.SessionSecurityMetrics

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
            refreshSessionProperties = refreshProperties(),
            sessionSecurityMetrics = mockk<SessionSecurityMetrics>(relaxed = true),
            deletionMarkerStore = mockk(),
            corsAllowedOrigins = " https://one.example ,https://two.example, ,https://one.example ",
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
        assertThat(cors.allowedHeaders).contains("Idempotency-Key")
        assertThat(cors.allowedHeaders).contains("X-Participant-Token")
        assertThat(cors.allowedHeaders).contains("X-Member-Token")
        // The exact preflight iOS Safari sent to staging on 20 Dec 2026.
        assertThat(cors.checkHeaders(listOf("user-agent"))).isNotNull()
        assertThat(cors.allowedHeaders).doesNotContain("*")
        assertThat(cors.allowedHeaders).doesNotContain("X-Unapproved-Contract-Header")
        assertThat(cors.exposedHeaders).contains("X-Request-ID")
        assertThat(cors.exposedHeaders).contains("Retry-After")
        assertThat(cors.allowCredentials).isTrue()
    }

    private fun refreshProperties() = RefreshSessionProperties(
        keySecret = "test-refresh-session-key-that-is-at-least-thirty-two-bytes",
        retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
        allowedOrigins = listOf("https://one.example"),
        cookie = RefreshCookieProperties(
            name = "__Host-duit-refresh",
            secure = true,
            sameSite = "None"
        )
    )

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
