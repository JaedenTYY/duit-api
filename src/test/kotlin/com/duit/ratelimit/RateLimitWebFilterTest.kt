package com.duit.ratelimit

import com.duit.common.RequestCorrelationWebFilter
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.server.WebFilterChain
import org.springframework.web.server.WebHandler
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RateLimitWebFilterTest {
    private val now = Instant.parse("2026-07-28T10:00:00Z")
    private val properties = RateLimitProperties(
        enabled = true,
        keySecret = testRateLimitKey(),
        policies = policies()
    )
    private val coordinator = mockk<RateLimitCoordinator>()
    private val handlerInvocations = AtomicInteger()
    private val filter = RateLimitWebFilter(
        properties,
        coordinator,
        ClientIpResolver(properties),
        RateLimitErrorWriter(jacksonObjectMapper()),
        refreshProperties()
    )
    private val client = WebTestClient.bindToWebHandler(
        WebHandler { exchange ->
            handlerInvocations.incrementAndGet()
            exchange.response.statusCode = HttpStatus.NO_CONTENT
            exchange.response.setComplete()
        }
    )
        .webFilter(RequestCorrelationWebFilter(Clock.fixed(now, ZoneOffset.UTC)))
        .webFilter(filter)
        .build()

    @BeforeEach
    fun resetInvocations() {
        handlerInvocations.set(0)
    }

    @Test
    fun `login exhaustion returns correlated JSON 429 with retry headers`() {
        val requestId = "018f86a7-4b3c-7d2a-8b20-4fb94f77c921"
        every { coordinator.check(RateLimitPolicyNames.LOGIN_IP, any()) } returns Mono.just(
            denied(RateLimitPolicyNames.LOGIN_IP, 10, Duration.ofMillis(1501))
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

        assertThat(handlerInvocations.get()).isZero()
    }

    @Test
    fun `guest token rotation retains one independent IP identity`() {
        val calls = mutableListOf<List<RateLimitCheck>>()
        every { coordinator.checkAll(any()) } answers {
            calls += firstArg<List<RateLimitCheck>>()
            Mono.just(allowedCombined())
        }

        client.get().uri("/guest/bills/token-one").exchange().expectStatus().isNoContent
        client.get().uri("/guest/bills/token-two").exchange().expectStatus().isNoContent

        assertThat(calls).hasSize(2)
        assertThat(calls.map { it.first().policyName })
            .containsOnly(RateLimitPolicyNames.GUEST_READ_IP)
        assertThat(calls.map { it.first().subject.canonicalValue }.distinct()).hasSize(1)
        assertThat(calls.map { it.last().subject.canonicalValue }.distinct()).hasSize(2)
        assertThat(handlerInvocations.get()).isEqualTo(2)
    }

    @Test
    fun `guest read and write use distinct independent policy pairs`() {
        val calls = mutableListOf<List<RateLimitCheck>>()
        every { coordinator.checkAll(any()) } answers {
            calls += firstArg<List<RateLimitCheck>>()
            Mono.just(allowedCombined())
        }

        client.get().uri("/guest/bills/shared").exchange().expectStatus().isNoContent
        client.post().uri("/guest/bills/shared/join").exchange().expectStatus().isNoContent

        assertThat(calls[0].map { it.policyName }).containsExactly(
            RateLimitPolicyNames.GUEST_READ_IP,
            RateLimitPolicyNames.GUEST_READ_TOKEN_IP
        )
        assertThat(calls[1].map { it.policyName }).containsExactly(
            RateLimitPolicyNames.GUEST_WRITE_IP,
            RateLimitPolicyNames.GUEST_WRITE_TOKEN_IP
        )
    }

    @Test
    fun `guest denial never invokes lookup and omits misleading combined limit headers`() {
        every { coordinator.checkAll(any()) } returns Mono.just(
            RateLimitDecision(
                allowed = false,
                policyName = "combined",
                effectiveLimit = Long.MAX_VALUE,
                remaining = null,
                retryAfter = Duration.ofSeconds(17),
                resetAt = null
            )
        )

        client.get().uri("/guest/bills/rotated-token")
            .exchange()
            .expectStatus().isEqualTo(429)
            .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "17")
            .expectHeader().doesNotExist("RateLimit-Limit")
            .expectBody()
            .jsonPath("$.error.message")
            .isEqualTo("Too many requests. Please try again later.")

        assertThat(handlerInvocations.get()).isZero()
    }

    @Test
    fun `refresh applies IP and privacy-hashed session policies before its handler`() {
        val checks = mutableListOf<RateLimitCheck>()
        every { coordinator.checkAll(any()) } answers {
            checks += firstArg<List<RateLimitCheck>>()
            Mono.just(allowedCombined())
        }

        client.post()
            .uri("/auth/refresh")
            .cookie("duit-refresh", "opaque-refresh-cookie")
            .exchange()
            .expectStatus().isNoContent

        assertThat(checks.map { it.policyName }).containsExactly(
            RateLimitPolicyNames.REFRESH_IP,
            RateLimitPolicyNames.REFRESH_SESSION
        )
        assertThat(checks.map { it.subject.type }).containsExactly(
            RateLimitSubjectTypes.IP,
            RateLimitSubjectTypes.REFRESH_SESSION
        )
        assertThat(handlerInvocations.get()).isOne()
    }

    @Test
    fun `refresh denial occurs before session lookup and uses a correlated envelope`() {
        every { coordinator.checkAll(any()) } returns Mono.just(
            RateLimitDecision(
                false,
                "combined",
                Long.MAX_VALUE,
                null,
                Duration.ofSeconds(12),
                null
            )
        )

        client.post()
            .uri("/auth/refresh")
            .cookie("duit-refresh", "unknown-refresh-cookie")
            .exchange()
            .expectStatus().isEqualTo(429)
            .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "12")
            .expectHeader().exists("X-Request-ID")
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("ERR_RATE_LIMIT_429")
            .jsonPath("$.error.requestId").isNotEmpty

        assertThat(handlerInvocations.get()).isZero()
    }

    @Test
    fun `valid and invalid guest tokens have indistinguishable denial envelopes`() {
        every { coordinator.checkAll(any()) } returns Mono.just(
            RateLimitDecision(
                false,
                "combined",
                Long.MAX_VALUE,
                null,
                Duration.ofSeconds(9),
                null
            )
        )

        val valid = guestDenial("/guest/bills/valid-token")
        val invalid = guestDenial("/guest/bills/guessed-token")
        val mapper = jacksonObjectMapper()
        val validJson = mapper.readTree(body(valid)).also {
            (it.at("/error") as com.fasterxml.jackson.databind.node.ObjectNode).remove("requestId")
        }
        val invalidJson = mapper.readTree(body(invalid)).also {
            (it.at("/error") as com.fasterxml.jackson.databind.node.ObjectNode).remove("requestId")
        }

        assertThat(valid.status).isEqualTo(invalid.status)
        assertThat(valid.responseHeaders.getFirst(HttpHeaders.RETRY_AFTER))
            .isEqualTo(invalid.responseHeaders.getFirst(HttpHeaders.RETRY_AFTER))
        assertThat(validJson).isEqualTo(invalidJson)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/receipt/upload",
            "/statements/upload",
            "/bills/from-receipt"
        ]
    )
    fun `denied upload never subscribes to request body`(path: String) {
        val subscribed = AtomicBoolean()
        val policy = if (path == "/statements/upload") {
            RateLimitPolicyNames.STATEMENT_PROCESSING
        } else {
            RateLimitPolicyNames.RECEIPT_PROCESSING
        }
        every { coordinator.check(policy, any()) } returns Mono.just(
            denied(policy, 1, Duration.ofSeconds(30))
        )

        val body = Flux.defer {
            subscribed.set(true)
            Flux.just(DefaultDataBufferFactory().wrap(byteArrayOf(1, 2, 3)))
        }
        val request = MockServerHttpRequest.post(path)
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(body)
        val principal = UsernamePasswordAuthenticationToken(USER_ID, "credentials")
        val exchange = MockServerWebExchange.from(request)
            .mutate()
            .principal(Mono.just(principal))
            .build()
        val chain = WebFilterChain { current -> current.request.body.then() }

        applyWithCorrelation(exchange, chain)

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        assertThat(subscribed).isFalse()
        verify(exactly = 0) { coordinator.recordConsumedPermit(any(), any()) }
    }

    @Test
    fun `allowed upload records typed permit before subscribing to body`() {
        val subscribed = AtomicBoolean()
        every {
            coordinator.check(RateLimitPolicyNames.RECEIPT_PROCESSING, any())
        } returns Mono.just(allowed(RateLimitPolicyNames.RECEIPT_PROCESSING))
        every { coordinator.recordConsumedPermit(any(), any()) } just runs
        val request = MockServerHttpRequest.post("/receipt/upload")
            .body(
                Flux.defer {
                    subscribed.set(true)
                    Flux.just(DefaultDataBufferFactory().wrap(byteArrayOf(1)))
                }
            )
        val exchange = MockServerWebExchange.from(request)
            .mutate()
            .principal(Mono.just(UsernamePasswordAuthenticationToken(USER_ID, "credentials")))
            .build()

        applyWithCorrelation(
            exchange,
            WebFilterChain { current -> current.request.body.then() }
        )

        assertThat(subscribed).isTrue()
        verify(exactly = 1) {
            coordinator.recordConsumedPermit(
                any(),
                match {
                    it.policyName == RateLimitPolicyNames.RECEIPT_PROCESSING &&
                        it.subject.type == RateLimitSubjectTypes.USER &&
                        it.subject.canonicalValue == USER_ID.toString()
                }
            )
        }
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
        verify(exactly = 0) { coordinator.checkAll(any()) }
    }

    private fun guestDenial(path: String): EntityExchangeResult<ByteArray> =
        client.get().uri(path)
            .exchange()
            .expectStatus().isEqualTo(429)
            .expectBody()
            .returnResult()

    private fun applyWithCorrelation(
        exchange: ServerWebExchange,
        chain: WebFilterChain
    ) {
        RequestCorrelationWebFilter(Clock.fixed(now, ZoneOffset.UTC))
            .filter(
                exchange,
                WebFilterChain { current -> filter.filter(current, chain) }
            )
            .block()
    }

    private fun body(result: EntityExchangeResult<ByteArray>): String =
        String(requireNotNull(result.responseBody), StandardCharsets.UTF_8)

    private fun denied(policy: String, capacity: Long, retryAfter: Duration) =
        RateLimitDecision(
            false,
            policy,
            capacity,
            0,
            retryAfter,
            now.plus(retryAfter)
        )

    private fun allowed(policy: String) =
        RateLimitDecision(true, policy, 10, 9, Duration.ZERO, now.plusSeconds(60))

    private fun allowedCombined() =
        RateLimitDecision(true, "combined", Long.MAX_VALUE, null, Duration.ZERO, null)

    private fun policies() = mapOf(
        RateLimitPolicyNames.LOGIN_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.REGISTER_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.REFRESH_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.REFRESH_SESSION to policy(RateLimitIdentityStrategy.REFRESH_SESSION),
        RateLimitPolicyNames.LOGOUT_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.RECEIPT_PROCESSING to policy(RateLimitIdentityStrategy.USER),
        RateLimitPolicyNames.STATEMENT_PROCESSING to policy(RateLimitIdentityStrategy.USER),
        RateLimitPolicyNames.GUEST_READ_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.GUEST_READ_TOKEN_IP to policy(RateLimitIdentityStrategy.GUEST_TOKEN_AND_IP),
        RateLimitPolicyNames.GUEST_WRITE_IP to policy(RateLimitIdentityStrategy.IP),
        RateLimitPolicyNames.GUEST_WRITE_TOKEN_IP to policy(RateLimitIdentityStrategy.GUEST_TOKEN_AND_IP),
        RateLimitPolicyNames.AUTHENTICATED_FALLBACK to policy(RateLimitIdentityStrategy.USER)
    )

    private fun policy(strategy: RateLimitIdentityStrategy) =
        RateLimitPolicyProperties(
            10,
            10,
            Duration.ofMinutes(1),
            identityStrategy = strategy
        )

    private fun refreshProperties() = com.duit.auth.RefreshSessionProperties(
        keySecret = "test-refresh-session-key-that-is-at-least-thirty-two-bytes",
        retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
        allowedOrigins = listOf("http://localhost:5173"),
        cookie = com.duit.auth.RefreshCookieProperties(
            name = "duit-refresh",
            secure = false,
            sameSite = "Lax"
        )
    )

    private companion object {
        val USER_ID: UUID = UUID.fromString("6bc4cb38-a8df-43aa-94cc-312a30643ce8")
    }
}
