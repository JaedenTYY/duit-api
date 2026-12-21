package com.duit.provider

import com.duit.gmail.EmailReceiptParsingService
import com.duit.gmail.GeminiEmailReceiptParsingProvider
import com.duit.gmail.GmailMessage
import com.duit.gmail.GmailValidationException
import com.duit.statement.GeminiStatementParsingProvider
import com.duit.statement.StatementDirection
import com.duit.statement.StatementParsingService
import com.duit.statement.StatementValidationException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@ExtendWith(OutputCaptureExtension::class)
class GeminiExtractionAdaptersTest {
    enum class Capability { STATEMENT, GMAIL }

    private val mapper = jacksonObjectMapper()
    private val receivedAt = Instant.parse("2026-01-20T08:00:00Z")
    private val message = GmailMessage("synthetic-id", "sender@example.test", "Synthetic receipt", receivedAt, EMAIL_TEXT)
    private val amount = BigDecimal("12.3456")
    private val statementRow = mapOf(
        "date" to "2026-01-20", "description" to "Debit row", "merchantName" to "Synthetic shop",
        "amount" to amount, "currency" to "MYR", "direction" to "debit"
    )
    private val receipt = mapOf(
        "occurredAt" to receivedAt.toString(), "merchantName" to "Synthetic shop", "amount" to amount, "currency" to "MYR"
    )

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `both registries select Gemini and preserve original prompts and exact financial fields`(vertex: Boolean) {
        val rows = listOf(statementRow, statementRow + ("direction" to "credit"))
        fixture({ it.reply(envelope(mapper.writeValueAsString(mapOf("rows" to rows)))) }, vertex = vertex) { transport, calls ->
            val adapter = GeminiStatementParsingProvider(mapper, transport)
            val actual = StatementParsingService(listOf(adapter), "ai", "gemini")
                .parse(STATEMENT_TEXT).block()!!
            assertEquals(listOf(StatementDirection.debit, StatementDirection.credit), actual.map { it.direction })
            assertTrue(actual.all { it.amount == amount && it.currency == "MYR" })
            assertEquals(Instant.parse("2026-01-20T04:00:00Z"), actual.first().occurredAt)
            verifyRequest(calls.single(), STATEMENT_TEXT, 32_768, vertex)
        }
        fixture({ it.reply(envelope(mapper.writeValueAsString(receipt), split = true)) }, vertex = vertex) { transport, calls ->
            val adapter = GeminiEmailReceiptParsingProvider(mapper, transport)
            val actual = EmailReceiptParsingService(listOf(adapter), "google", "gemini").parse(message).block()!!
            assertEquals("Synthetic shop", actual.merchantName)
            assertEquals(amount, actual.amount)
            assertEquals("MYR", actual.currency)
            assertEquals(receivedAt, actual.occurredAt)
            verifyRequest(calls.single(), EMAIL_TEXT, 1600, vertex)
        }
    }

    @Test
    fun `statement accepts a representative full 500 row JSON response and rejects 501 rows`() {
        val rows = (1..501).map { statementRow + ("description" to "Synthetic statement debit row number $it") }
        for (size in 500..501) {
            fixture({ it.reply(envelope(mapper.writeValueAsString(mapOf("rows" to rows.take(size))))) }) { transport, calls ->
                val result = GeminiStatementParsingProvider(mapper, transport).parse(STATEMENT_TEXT)
                if (size == 500) {
                    val actual = result.block()!!
                    assertEquals(500, actual.size)
                    assertEquals("Synthetic statement debit row number 500", actual.last().description)
                } else {
                    assertFailure(ProviderFailureReason.INVALID_RESPONSE, result)
                }
                verifyRequest(calls.single(), STATEMENT_TEXT, 32_768)
            }
        }
    }

    @Test
    fun `registry size limits reject inputs before any network request`() {
        fixture({ it.reply("unexpected") }) { transport, calls ->
            val statements = StatementParsingService(listOf(GeminiStatementParsingProvider(mapper, transport)), "gemini", "qwen")
            val emails = EmailReceiptParsingService(listOf(GeminiEmailReceiptParsingProvider(mapper, transport)), "google", "gemini")
            assertThrows(StatementValidationException::class.java) { statements.parse("x".repeat(120_001)).block() }
            assertThrows(GmailValidationException::class.java) { emails.parse(message.copy(body = "x".repeat(50_001))).block() }
            assertTrue(calls.isEmpty())
        }
    }

    @ParameterizedTest
    @EnumSource(Capability::class)
    fun `invalid documents and incomplete or refused generations fail without repair or retry`(
        capability: Capability, output: CapturedOutput
    ) {
        val dateField = if (capability == Capability.STATEMENT) "date" else "occurredAt"
        val valid = if (capability == Capability.STATEMENT) statementRow else receipt
        fun document(fields: Map<String, Any>): String = mapper.writeValueAsString(
            if (capability == Capability.STATEMENT) mapOf("rows" to listOf(fields)) else fields
        )
        val validJson = document(valid)
        val badFields = listOf(
            valid + ("amount" to BigDecimal.ZERO),
            valid + ("amount" to BigDecimal("-1.00")),
            valid + ("amount" to BigDecimal("1.23456")),
            valid + ("currency" to "BAD"),
            valid + (dateField to "invalid-date"),
            valid - "merchantName",
            valid - "amount"
        ) + if (capability == Capability.STATEMENT) listOf(valid - "description", valid + ("direction" to "invalid")) else emptyList()
        val invalidResponses = badFields.map { envelope(document(it)) } + listOf(
            envelope("not-json $UPSTREAM_TEXT"),
            envelope("$validJson {}"),
            envelope(" "),
            envelope("null"),
            envelope(validJson, finishReason = "MAX_TOKENS"),
            envelope(validJson, finishReason = "SAFETY"),
            envelope(validJson, blocked = true),
            envelope(validJson, finishReason = null),
            """{"promptFeedback":{"blockReason":"SAFETY"},"candidates":[]}""",
            """{"candidates":[]}""",
            "not-json $UPSTREAM_TEXT",
            envelope(validJson) + " {}",
            ""
        )
        for (response in invalidResponses) {
            fixture({ it.reply(response) }) { transport, calls ->
                assertFailure(ProviderFailureReason.INVALID_RESPONSE, parse(capability, transport))
                assertEquals(1, calls.size)
            }
        }
        assertSanitized(output)
    }

    @ParameterizedTest
    @EnumSource(Capability::class)
    fun `HTTP authorization rate limits and upstream failures are classified and retries are bounded`(
        capability: Capability, output: CapturedOutput
    ) {
        for (status in listOf(401, 403, 429, 500, 503)) {
            fixture({ it.reply(UPSTREAM_TEXT, status, retryAfter = "0") }) { transport, calls ->
                val expected = if (status in listOf(401, 403)) ProviderFailureReason.REAUTH_REQUIRED else ProviderFailureReason.UNAVAILABLE
                val failure = assertFailure(expected, parse(capability, transport))
                assertEquals(status, failure.status)
                assertEquals(if (status in listOf(429, 503)) 2 else 1, calls.size)
            }
        }
        assertSanitized(output)
    }

    @ParameterizedTest
    @EnumSource(Capability::class)
    fun `an interrupted connection or slow request fails within its budget without replay`(capability: Capability) {
        fixture({ it.close() }) { transport, calls ->
            assertFailure(ProviderFailureReason.UNAVAILABLE, parse(capability, transport))
            assertEquals(1, calls.size)
        }
        val release = CountDownLatch(1)
        fixture({ release.await(5, TimeUnit.SECONDS); it.close() }, timeoutSeconds = 1) { transport, calls ->
            try {
                assertFailure(ProviderFailureReason.TIMEOUT, parse(capability, transport))
                assertEquals(1, calls.size)
            } finally {
                release.countDown()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Capability::class)
    fun `cancellation propagates through an in-flight provider request`(capability: Capability) {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        fixture({ received.countDown(); release.await(5, TimeUnit.SECONDS); it.close() }) { transport, calls ->
            try {
                val call = parse(capability, transport).doFinally { if (it == SignalType.CANCEL) cancelled.countDown() }
                StepVerifier.create(call)
                    .then { assertTrue(received.await(3, TimeUnit.SECONDS)) }
                    .thenCancel()
                    .verify(Duration.ofSeconds(5))
                assertTrue(cancelled.await(2, TimeUnit.SECONDS))
                assertEquals(1, calls.size)
            } finally {
                release.countDown()
            }
        }
    }

    private fun parse(capability: Capability, transport: GeminiJsonTransport): Mono<*> = when (capability) {
        Capability.STATEMENT -> GeminiStatementParsingProvider(mapper, transport).parse(STATEMENT_TEXT)
        Capability.GMAIL -> GeminiEmailReceiptParsingProvider(mapper, transport).parse(message)
    }

    private fun assertFailure(reason: ProviderFailureReason, result: Mono<*>): ProviderFailure {
        val failure = assertThrows(ProviderFailure::class.java) { result.block(Duration.ofSeconds(5)) }
        assertEquals(reason, failure.reason)
        assertEquals("External service unavailable", failure.message)
        assertNull(failure.cause)
        return failure
    }

    private fun assertSanitized(output: CapturedOutput) {
        for (text in listOf(API_KEY, STATEMENT_TEXT, EMAIL_TEXT, UPSTREAM_TEXT)) {
            assertFalse(output.all.contains(text), "Provider data leaked into logs")
        }
    }

    private fun verifyRequest(request: Call, promptMarker: String, outputTokens: Int, vertex: Boolean = false) {
        assertEquals(if (vertex) VERTEX_PATH else "/v1beta/models/gemini-test:generateContent", request.target)
        assertEquals(if (vertex) null else API_KEY, request.apiKey)
        assertEquals(if (vertex) "Bearer synthetic-access-token" else null, request.authorization)
        val body = mapper.readTree(request.body)
        assertTrue(body.path("systemInstruction").path("parts").path(0).path("text").asText().isNotBlank())
        assertTrue(body.path("contents").path(0).path("parts").path(0).path("text").asText().contains(promptMarker))
        assertEquals("application/json", body.path("generationConfig").path("responseMimeType").asText())
        assertEquals(outputTokens, body.path("generationConfig").path("maxOutputTokens").asInt())
    }

    private fun envelope(text: String, finishReason: String? = "STOP", split: Boolean = false, blocked: Boolean = false): String {
        val parts = if (split) {
            val middle = text.length / 2
            listOf(mapOf("thought" to true, "text" to UPSTREAM_TEXT),
                mapOf("text" to text.take(middle)), mapOf("text" to text.drop(middle)))
        } else listOf(mapOf("text" to text))
        return mapper.writeValueAsString(mapOf("candidates" to listOf(mapOf(
            "finishReason" to finishReason, "content" to mapOf("parts" to parts),
            "safetyRatings" to listOf(mapOf("blocked" to blocked))
        ))))
    }

    private fun fixture(
        respond: (HttpExchange) -> Unit,
        timeoutSeconds: Long = 4,
        vertex: Boolean = false,
        execute: (GeminiJsonTransport, ConcurrentLinkedQueue<Call>) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = ConcurrentLinkedQueue<Call>()
        server.createContext("/") { exchange ->
            exchange.use {
                calls += Call(it.requestURI.toString(), it.requestHeaders.getFirst("x-goog-api-key"),
                    it.requestHeaders.getFirst("Authorization"),
                    it.requestBody.bufferedReader().use { stream -> stream.readText() })
                respond(it)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val access = if (vertex) mockk<VertexAiAccess> {
                every { baseUrl } returns url
                every { path } returns VERTEX_PATH
                every { model } returns "gemini-3.5-flash-lite"
                every { token() } returns Mono.just("synthetic-access-token")
            } else null
            execute(GeminiJsonTransport(API_KEY, url, "gemini-test", mapper, timeoutSeconds, access), calls)
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.reply(body: String, status: Int = 200, retryAfter: String? = null) {
        responseHeaders.add("Content-Type", "application/json")
        retryAfter?.let { responseHeaders.add("Retry-After", it) }
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private data class Call(val target: String, val apiKey: String?, val authorization: String?, val body: String)

    companion object {
        private const val VERTEX_PATH = "/v1/projects/example-project/locations/global/publishers/google/models/gemini-3.5-flash-lite:generateContent"
        private const val API_KEY = "gemini-fixture-key"
        private const val STATEMENT_TEXT = "synthetic-private-statement-marker"
        private const val EMAIL_TEXT = "synthetic-private-email-marker"
        private const val UPSTREAM_TEXT = "synthetic-private-upstream-marker"
    }
}
