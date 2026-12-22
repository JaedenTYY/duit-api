package com.duit.config

import com.duit.auth.JwtService
import com.duit.auth.ValidatedAccessToken
import com.duit.common.ErrorCode
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.every
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("test")
class ApiRuntimeContractIntegrationTest {
    @Autowired
    private lateinit var webClient: WebTestClient

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @MockkBean
    private lateinit var jwtService: JwtService

    @MockkBean
    private lateinit var deletionMarkerStore: com.duit.privacy.DeletionMarkerStore

    private val userId = UUID.fromString("9da8a0df-301d-4b17-8499-d43ee964fb27")

    @BeforeEach
    fun setUp() {
        every { jwtService.validateAccessToken("valid-token") } returns ValidatedAccessToken(
            userId = userId,
            jti = "api-contract-jti",
            issuedAt = Instant.parse("2026-07-27T00:00:00Z"),
            expiresAt = Instant.parse("2026-07-28T00:00:00Z"),
            acceptedUntil = Instant.parse("2026-07-28T00:00:30Z")
        )
        coEvery { jwtService.isTokenBlocked(match { it.jti == "api-contract-jti" }) } returns false
        every { deletionMarkerStore.isMarked(any()) } returns reactor.core.publisher.Mono.just(false)
    }

    @Test
    fun `management metrics stay authenticated and probes stay disabled`() {
        webClient.get().uri("/actuator/prometheus").exchange()
            .expectStatus().isUnauthorized

        webClient.get().uri("/actuator/prometheus")
            .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
            .accept(MediaType.TEXT_PLAIN)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .value { org.junit.jupiter.api.Assertions.assertTrue(requireNotNull(it).contains("jvm_memory_used_bytes")) }

        listOf("/actuator/env", "/actuator/health/liveness", "/actuator/health/readiness").forEach { path ->
            webClient.get().uri(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
                .exchange()
                .expectStatus().isNotFound
        }
    }

    @Test
    fun `invalid transaction idempotency key syntax returns controlled validation error`() {
        val result = authorizedPost("/transactions")
            .header("Idempotency-Key", "not allowed")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(validCreateTransactionJson())
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertError(result, ErrorCode.ERR_VALIDATION_001.name)
    }

    @Test
    fun `invalid guest join idempotency key syntax returns controlled validation error`() {
        val result = webClient.post()
            .uri("/guest/bills/share-token/join")
            .header("Idempotency-Key", "not allowed")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"displayName":"Guest"}""")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertError(result, ErrorCode.ERR_VALIDATION_001.name)
    }

    @Test
    fun `missing required body and header return controlled bad requests`() {
        val missingBody = authorizedPost("/transactions")
            .header("Idempotency-Key", "valid-key")
            .contentType(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        val missingHeader = authorizedPost("/transactions")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(validCreateTransactionJson())
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertError(missingBody, ErrorCode.ERR_BAD_REQUEST_001.name)
        assertError(missingHeader, ErrorCode.ERR_BAD_REQUEST_001.name)
    }

    @Test
    fun `transaction pagination rejects invalid bounds and unpaired cursors before service execution`() {
        listOf(
            "/transactions?limit=0",
            "/transactions?limit=101",
            "/transactions?cursor=2026-07-01T00:00:00Z",
            "/transactions?cursorId=11111111-1111-4111-8111-111111111111"
        ).forEach { uri ->
            val result = authorizedGet(uri)
                .exchange()
                .expectStatus().isBadRequest
                .expectBody()
                .returnResult()

            val code = body(result).at("/error/code").asText()
            org.assertj.core.api.Assertions.assertThat(code)
                .describedAs(uri)
                .isIn(ErrorCode.ERR_VALIDATION_001.name, ErrorCode.ERR_BAD_REQUEST_001.name)
        }
    }

    @Test
    fun `monthly summary rejects invalid month before reporting period construction`() {
        listOf(0, 13).forEach { month ->
            val result = authorizedGet("/transactions/summary/monthly?year=2026&month=$month")
                .exchange()
                .expectStatus().isBadRequest
                .expectBody()
                .returnResult()

            assertError(result, ErrorCode.ERR_VALIDATION_001.name)
        }
    }

    @Test
    fun `monetary JSON number is rejected by runtime request binding`() {
        val result = authorizedPost("/transactions")
            .header("Idempotency-Key", "valid-key")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                """
                {
                  "amount":12.34,
                  "currency":"MYR",
                  "occurredAt":"2026-07-01T00:00:00Z",
                  "fxRate":null
                }
                """.trimIndent()
            )
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertError(result, ErrorCode.ERR_BAD_REQUEST_001.name)
    }

    private fun authorizedGet(uri: String): WebTestClient.RequestHeadersSpec<*> =
        webClient.get()
            .uri(uri)
            .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")

    private fun authorizedPost(uri: String): WebTestClient.RequestBodySpec =
        webClient.post()
            .uri(uri)
            .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")

    private fun validCreateTransactionJson() =
        """
        {
          "amount":"12.34",
          "currency":"MYR",
          "occurredAt":"2026-07-01T00:00:00Z",
          "fxRate":null,
          "rememberMerchantCategory":false
        }
        """.trimIndent()

    private fun assertError(result: EntityExchangeResult<ByteArray>, code: String) {
        org.junit.jupiter.api.Assertions.assertEquals(code, body(result).at("/error/code").asText())
        org.junit.jupiter.api.Assertions.assertFalse(body(result).at("/error/requestId").asText().isBlank())
    }

    private fun body(result: EntityExchangeResult<ByteArray>) =
        objectMapper.readTree(String(requireNotNull(result.responseBody), StandardCharsets.UTF_8))
}
