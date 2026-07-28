package com.duit.ratelimit

import com.duit.common.RequestCorrelationWebFilter
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.server.WebHandler
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class RateLimitWebFilterTest {
    private val now = Instant.parse("2026-07-28T10:00:00Z")
    private val properties = RateLimitProperties(
        enabled = true,
        keySecret = testRateLimitKey(),
        policies = policies()
    )
    private val coordinator = mockk<RateLimitCoordinator>()
    private val filter = RateLimitWebFilter(
        properties,
        coordinator,
        ClientIpResolver(properties),
        RateLimitErrorWriter(jacksonObjectMapper())
    )
    private val client = WebTestClient.bindToWebHandler(
        WebHandler { exchange ->
            exchange.response.statusCode = HttpStatus.NO_CONTENT
            exchange.response.setComplete()
        }
    )
        .webFilter(RequestCorrelationWebFilter(Clock.fixed(now, ZoneOffset.UTC)))
        .webFilter(filter)
        .build()

    @Test
    fun `login exhaustion returns correlated JSON 429 with retry headers`() {
        val requestId = "018f86a7-4b3c-7d2a-8b20-4fb94f77c921"
        every { coordinator.check(RateLimitWebFilter.LOGIN_IP, any()) } returns Mono.just(
            RateLimitDecision(
                false,
                RateLimitWebFilter.LOGIN_IP,
                10,
                0,
                Duration.ofMillis(1501),
                now.plusSeconds(2)
            )
        )

        client.post().uri("/auth/login")
            .header("X-Request-ID", requestId)
            .exchange()
            .expectStatus().isEqualTo(429)
            .expectHeader().valueEquals("X-Request-ID", requestId)
            .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "2")
            .expectHeader().valueEquals("RateLimit-Limit", "10")
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("ERR_RATE_LIMIT_429")
            .jsonPath("$.error.requestId").isEqualTo(requestId)
    }

    @Test
    fun `Redis outage is 503 rather than quota exhaustion`() {
        every { coordinator.check(any(), any()) } returns Mono.error(
            RateLimitServiceUnavailableException("auth-login-ip", IllegalStateException("redis"))
        )
        client.post().uri("/auth/login").exchange()
            .expectStatus().isEqualTo(503)
            .expectHeader().exists("X-Request-ID")
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("ERR_RATE_LIMIT_SERVICE_503")
    }

    @Test
    fun `health and preflight requests are never charged`() {
        client.get().uri("/actuator/health").exchange().expectStatus().isNoContent
        client.method(HttpMethod.OPTIONS).uri("/auth/login").exchange().expectStatus().isNoContent
        verify(exactly = 0) { coordinator.check(any(), any()) }
    }

    @Test
    fun `specialized route reaches controller protection without fallback double charge`() {
        client.post().uri("/receipt/upload").exchange().expectStatus().isNoContent
        verify(exactly = 0) { coordinator.check(any(), any()) }
    }

    private fun policies() = listOf(
        RateLimitWebFilter.LOGIN_IP,
        RateLimitWebFilter.REGISTER_IP,
        RateLimitWebFilter.GUEST_READ,
        RateLimitWebFilter.GUEST_WRITE,
        RateLimitWebFilter.AUTHENTICATED_FALLBACK
    ).associateWith {
        RateLimitPolicyProperties(10, 10, Duration.ofMinutes(1))
    }
}
