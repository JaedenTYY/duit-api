package com.duit.config

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.JwtService
import com.duit.auth.ValidatedAccessToken
import com.duit.common.ApiResponse
import com.duit.common.ErrorCode
import com.duit.common.RequestCorrelation
import com.duit.common.toApiResponse
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.swagger.v3.oas.annotations.Hidden
import io.jsonwebtoken.JwtException
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import com.duit.privacy.DeletionMarkerStore

@ActiveProfiles("test")
@AutoConfigureWebTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.http.codecs.max-in-memory-size=1KB"]
)
@Import(RequestCorrelationTestController::class)
@ExtendWith(OutputCaptureExtension::class)
class AuthAndRequestCorrelationIntegrationTest {
    @Autowired
    private lateinit var webClient: WebTestClient

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @MockkBean
    private lateinit var jwtService: JwtService

    @MockkBean
    private lateinit var deletionMarkerStore: DeletionMarkerStore

    private val userId = UUID.fromString("f04ec67a-6174-4220-9554-0321e36b43ca")

    @BeforeEach
    fun setUp() {
        clearMocks(jwtService)
        every { jwtService.validateAccessToken("valid-token") } returns validatedToken()
        coEvery { jwtService.isTokenBlocked(match { it.jti == "valid-jti" }) } returns false
        every { deletionMarkerStore.isMarked(any()) } returns reactor.core.publisher.Mono.just(false)
    }

    @Test
    fun `valid incoming request ID is preserved in success header and body`() {
        val requestId = UUID.fromString("ab85580b-15ff-4a40-96ed-604531f410ec")

        val result = webClient.get()
            .uri("/auth/test-support/success")
            .header(RequestCorrelation.HEADER_NAME, requestId.toString())
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        assertCorrelation(result, "$.meta.requestId", requestId)
    }

    @Test
    fun `missing request ID is generated and malformed input is replaced`() {
        val generated = webClient.get()
            .uri("/auth/test-support/success")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        val malformed = "not-a-uuid-and-must-not-be-echoed"
        val replaced = webClient.get()
            .uri("/auth/test-support/success")
            .header(RequestCorrelation.HEADER_NAME, malformed)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        val generatedId = responseRequestId(generated)
        val replacedId = responseRequestId(replaced)
        UUID.fromString(generatedId)
        UUID.fromString(replacedId)
        assertNotEquals(malformed, replacedId)
        assertEquals(generatedId, bodyRequestId(generated, "$.meta.requestId"))
        assertEquals(replacedId, bodyRequestId(replaced, "$.meta.requestId"))
    }

    @Test
    fun `domain validation and generic errors use matching correlation IDs`() {
        val domain = webClient.get()
            .uri("/auth/test-support/domain-error")
            .exchange()
            .expectStatus().isEqualTo(409)
            .expectBody()
            .returnResult()
        val validation = webClient.post()
            .uri("/auth/test-support/validation")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"value":""}""")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()
        val generic = webClient.get()
            .uri("/auth/test-support/generic-error")
            .exchange()
            .expectStatus().is5xxServerError
            .expectBody()
            .returnResult()

        assertCorrelation(domain, "$.error.requestId")
        assertCorrelation(validation, "$.error.requestId")
        assertCorrelation(generic, "$.error.requestId")
        val genericBody = body(generic)
        assertEquals("An unexpected error occurred", genericBody.at("/error/message").asText())
        assertTrue("SIMULATED_CREDENTIAL_MATERIAL" !in genericBody.toString())
        assertTrue("SELECT" !in genericBody.toString())
        assertTrue("/srv/duit/private" !in genericBody.toString())
    }

    @Test
    fun `malformed JSON returns safe correlated bad request`() {
        val result = webClient.post()
            .uri("/auth/test-support/json")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"value":""")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertFrameworkError(
            result,
            ErrorCode.ERR_BAD_REQUEST_001.name,
            "Request body or parameter is invalid"
        )
    }

    @Test
    fun `missing query parameter and invalid UUID return controlled correlated bad requests`() {
        val missingParameter = webClient.get()
            .uri("/auth/test-support/required")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()
        val invalidUuid = webClient.get()
            .uri("/auth/test-support/uuid/not-a-uuid")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertFrameworkError(
            missingParameter,
            ErrorCode.ERR_BAD_REQUEST_001.name,
            "Required request value is missing"
        )
        assertFrameworkError(
            invalidUuid,
            ErrorCode.ERR_BAD_REQUEST_001.name,
            "Request body or parameter is invalid"
        )
    }

    @Test
    fun `handler method validation returns only controlled parameter details`() {
        val result = webClient.get()
            .uri("/auth/test-support/validated?limit=0")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()

        assertFrameworkError(
            result,
            ErrorCode.ERR_VALIDATION_001.name,
            "Request validation failed"
        )
        assertEquals("Limit must be positive", body(result).at("/error/fields/limit").asText())
    }

    @Test
    fun `unsupported media method not allowed and not acceptable preserve their status and headers`() {
        val unsupported = webClient.post()
            .uri("/auth/test-support/json")
            .contentType(MediaType.TEXT_PLAIN)
            .bodyValue("not-json")
            .exchange()
            .expectStatus().isEqualTo(415)
            .expectHeader().exists(HttpHeaders.ACCEPT)
            .expectBody()
            .returnResult()
        val methodNotAllowed = webClient.put()
            .uri("/auth/test-support/success")
            .exchange()
            .expectStatus().isEqualTo(405)
            .expectHeader().value(HttpHeaders.ALLOW) { assertTrue(it.contains("GET")) }
            .expectBody()
            .returnResult()
        val notAcceptable = webClient.get()
            .uri("/auth/test-support/success")
            .accept(MediaType.APPLICATION_XML)
            .exchange()
            .expectStatus().isEqualTo(406)
            .expectBody()
            .returnResult()

        assertFrameworkError(
            unsupported,
            ErrorCode.ERR_UNSUPPORTED_MEDIA_415.name,
            "Request media type is not supported"
        )
        assertFrameworkError(
            methodNotAllowed,
            ErrorCode.ERR_METHOD_NOT_ALLOWED_405.name,
            "HTTP method is not allowed"
        )
        assertFrameworkError(
            notAcceptable,
            ErrorCode.ERR_NOT_ACCEPTABLE_406.name,
            "Requested response format is not available"
        )
    }

    @Test
    fun `payload too large and unknown route use correlated standard envelopes`() {
        val oversizedPayload = """{"value":"${"x".repeat(2_048)}"}"""
        val payloadTooLarge = webClient.post()
            .uri("/auth/test-support/json")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(oversizedPayload)
            .exchange()
            .expectStatus().isEqualTo(413)
            .expectBody()
            .returnResult()
        val notFound = webClient.get()
            .uri("/auth/test-support/route-does-not-exist")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .returnResult()

        assertFrameworkError(
            payloadTooLarge,
            ErrorCode.ERR_PAYLOAD_TOO_LARGE_413.name,
            "Request payload is too large"
        )
        assertFrameworkError(
            notFound,
            ErrorCode.ERR_NOT_FOUND_404.name,
            "Resource not found"
        )
    }

    @Test
    fun `missing malformed expired and blocklisted tokens share the safe correlated 401 envelope`() {
        every { jwtService.validateAccessToken("malformed-token") } throws JwtException("signature details")
        every { jwtService.validateAccessToken("expired-token") } throws JwtException("expired at internal timestamp")
        every { jwtService.validateAccessToken("blocked-token") } returns validatedToken()
        coEvery { jwtService.isTokenBlocked(match { it.jti == "valid-jti" }) } returns true

        val results = listOf(
            protectedRequest(null),
            protectedRequest("malformed-token"),
            protectedRequest("expired-token"),
            protectedRequest("blocked-token")
        )

        results.forEach { result ->
            assertCorrelation(result, "$.error.requestId")
            val error = body(result).path("error")
            assertEquals("ERR_AUTH_001", error.path("code").asText())
            assertEquals("Authentication required", error.path("message").asText())
            assertEquals(MediaType.APPLICATION_JSON, result.responseHeaders.contentType)
        }
    }

    @Test
    fun `valid bearer token is parsed once and authenticated forbidden access uses correlated 403`() {
        val success = webClient.get()
            .uri("/correlation/test-support/protected")
            .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        assertCorrelation(success, "$.meta.requestId")
        verify(exactly = 1) { jwtService.validateAccessToken("valid-token") }

        clearMocks(jwtService)
        every { jwtService.validateAccessToken("valid-token") } returns validatedToken()
        coEvery { jwtService.isTokenBlocked(match { it.jti == "valid-jti" }) } returns false
        val forbidden = webClient.get()
            .uri("/admin/test-support")
            .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .returnResult()

        assertCorrelation(forbidden, "$.error.requestId")
        assertEquals("ERR_AUTH_003", body(forbidden).at("/error/code").asText())
        assertEquals("Access denied", body(forbidden).at("/error/message").asText())
    }

    @Test
    fun `parallel requests never exchange request IDs`() {
        val firstId = UUID.fromString("f6872108-5436-4b06-88ce-1583c693df34")
        val secondId = UUID.fromString("3e64ff4a-91d6-4d94-8315-31ddb488b4c8")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = CompletableFuture.supplyAsync({ correlatedSuccess(firstId) }, executor)
            val second = CompletableFuture.supplyAsync({ correlatedSuccess(secondId) }, executor)

            assertCorrelation(first.get(), "$.meta.requestId", firstId)
            assertCorrelation(second.get(), "$.meta.requestId", secondId)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `CORS exposes request ID without breaking allowed origins`() {
        webClient.get()
            .uri("/auth/test-support/success")
            .header(HttpHeaders.ORIGIN, "http://localhost:5173")
            .exchange()
            .expectStatus().isOk
            .expectHeader().value(
                HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS
            ) { value ->
                assertTrue(value.split(',').map(String::trim).containsAll(
                    listOf(RequestCorrelation.HEADER_NAME, "Retry-After", "RateLimit-Reset")
                ))
            }
            .expectHeader().exists(RequestCorrelation.HEADER_NAME)
    }

    @Test
    fun `CORS preflight remains available and exposes request ID`() {
        webClient.options()
            .uri("/correlation/test-support/protected")
            .header(HttpHeaders.ORIGIN, "http://localhost:5173")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
            .header(
                HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS,
                RequestCorrelation.HEADER_NAME
            )
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(
                HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN,
                "http://localhost:5173"
            )
            .expectHeader().value(
                RequestCorrelation.HEADER_NAME
            ) { UUID.fromString(it) }
    }

    @Test
    fun `CORS preflight permits transaction idempotency headers without wildcard expansion`() {
        webClient.options()
            .uri("/transactions")
            .header(HttpHeaders.ORIGIN, "http://localhost:5173")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .header(
                HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS,
                "authorization,content-type,idempotency-key"
            )
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(
                HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN,
                "http://localhost:5173"
            )
            .expectHeader().value(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS) { value ->
                val allowed = value.split(',').map { it.trim().lowercase() }.toSet()
                assertTrue("authorization" in allowed)
                assertTrue("content-type" in allowed)
                assertTrue("idempotency-key" in allowed)
                assertTrue("*" !in allowed)
                assertTrue("x-unapproved-contract-header" !in allowed)
            }
    }

    @Test
    fun `CORS preflight permits guest participant token header without wildcard expansion`() {
        webClient.options()
            .uri("/guest/bills/share-token/summary")
            .header(HttpHeaders.ORIGIN, "http://localhost:5173")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "x-participant-token")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(
                HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN,
                "http://localhost:5173"
            )
            .expectHeader().value(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS) { value ->
                val allowed = value.split(',').map { it.trim().lowercase() }.toSet()
                assertTrue("x-participant-token" in allowed)
                assertTrue("*" !in allowed)
                assertTrue("x-unapproved-contract-header" !in allowed)
            }
    }

    @Test
    fun `completion log contains the authoritative request ID`(output: CapturedOutput) {
        val requestId = UUID.fromString("2a53bf0c-8518-4dc7-94b0-27e55c2741ab")

        correlatedSuccess(requestId)

        // The line is written in doFinally, which can run just after the client has the response.
        val deadline = System.nanoTime() + 5_000_000_000
        while ("request completed requestId=$requestId" !in output.out && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(output.out.contains("request completed requestId=$requestId"))
        assertTrue(output.out.contains("route=/auth/test-support/success"))
    }

    private fun protectedRequest(token: String?): EntityExchangeResult<ByteArray> {
        val request = webClient.get().uri("/correlation/test-support/protected")
        if (token != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        return request.exchange()
            .expectStatus().isUnauthorized
            .expectBody()
            .returnResult()
    }

    private fun correlatedSuccess(requestId: UUID): EntityExchangeResult<ByteArray> =
        webClient.get()
            .uri("/auth/test-support/success")
            .header(RequestCorrelation.HEADER_NAME, requestId.toString())
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

    private fun assertCorrelation(
        result: EntityExchangeResult<ByteArray>,
        jsonPath: String,
        expected: UUID? = null
    ) {
        val headerId = responseRequestId(result)
        val bodyId = bodyRequestId(result, jsonPath)
        assertEquals(headerId, bodyId)
        if (expected != null) assertEquals(expected.toString(), headerId)
    }

    private fun assertFrameworkError(
        result: EntityExchangeResult<ByteArray>,
        code: String,
        message: String
    ) {
        assertCorrelation(result, "$.error.requestId")
        assertEquals(MediaType.APPLICATION_JSON, result.responseHeaders.contentType)
        assertEquals(code, body(result).at("/error/code").asText())
        assertEquals(message, body(result).at("/error/message").asText())
    }

    private fun responseRequestId(result: EntityExchangeResult<ByteArray>): String =
        requireNotNull(result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME))

    private fun bodyRequestId(result: EntityExchangeResult<ByteArray>, jsonPath: String): String {
        val pointer = jsonPath
            .removePrefix("$.")
            .split(".")
            .joinToString(separator = "/", prefix = "/")
        return body(result).at(pointer).asText()
    }

    private fun body(result: EntityExchangeResult<ByteArray>) =
        objectMapper.readTree(String(requireNotNull(result.responseBody), StandardCharsets.UTF_8))

    private fun validatedToken() = ValidatedAccessToken(
        userId = userId,
        jti = "valid-jti",
        issuedAt = Instant.parse("2026-07-27T00:00:00Z"),
        expiresAt = Instant.parse("2026-07-28T00:00:00Z"),
        acceptedUntil = Instant.parse("2026-07-28T00:00:30Z")
    )
}

@RestController
@Hidden
class RequestCorrelationTestController {
    @GetMapping("/auth/test-support/success")
    fun publicSuccess(exchange: ServerWebExchange): ApiResponse<String> =
        "ok".toApiResponse(exchange)

    @GetMapping("/auth/test-support/domain-error")
    fun domainError(): Nothing =
        throw EmailAlreadyExistsException("users_email_key SQL SIMULATED_CREDENTIAL_MATERIAL")

    @PostMapping("/auth/test-support/validation")
    fun validation(
        @Valid @RequestBody request: CorrelationValidationRequest,
        exchange: ServerWebExchange
    ): ApiResponse<String> = request.value.toApiResponse(exchange)

    @PostMapping(
        "/auth/test-support/json",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    fun json(
        @RequestBody request: CorrelationValidationRequest,
        exchange: ServerWebExchange
    ): ApiResponse<String> = request.value.toApiResponse(exchange)

    @GetMapping("/auth/test-support/required")
    fun required(
        @RequestParam value: String,
        exchange: ServerWebExchange
    ): ApiResponse<String> = value.toApiResponse(exchange)

    @GetMapping("/auth/test-support/uuid/{id}")
    fun uuid(
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<String> = id.toString().toApiResponse(exchange)

    @GetMapping("/auth/test-support/validated")
    fun validated(
        @RequestParam @Min(value = 1, message = "Limit must be positive") limit: Int,
        exchange: ServerWebExchange
    ): ApiResponse<Int> = limit.toApiResponse(exchange)

    @GetMapping("/auth/test-support/generic-error")
    fun genericError(): Nothing =
        throw IllegalStateException(
            "SIMULATED_CREDENTIAL_MATERIAL SELECT * FROM users /srv/duit/private/key.json"
        )

    @GetMapping("/correlation/test-support/protected")
    fun protectedSuccess(exchange: ServerWebExchange): ApiResponse<String> =
        "authenticated".toApiResponse(exchange)

    @GetMapping("/admin/test-support")
    fun forbidden(exchange: ServerWebExchange): ApiResponse<String> =
        "should-not-run".toApiResponse(exchange)
}

data class CorrelationValidationRequest(
    @field:NotBlank(message = "Value is required")
    val value: String
)
