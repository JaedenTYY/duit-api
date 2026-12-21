package com.duit.provider

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

class ProviderSupportTest {
    @Test
    fun `retry after is capped and safely parsed`() {
        assertEquals(Duration.ofSeconds(2), ProviderHttp.retryDelay("2"))
        listOf("3", "-1", "bad", "999999999999999999999").forEach { assertNull(ProviderHttp.retryDelay(it)) }
        assertEquals(Duration.ofSeconds(1), ProviderHttp.retryDelay("Tue, 01 Jan 2030 00:00:01 GMT", Instant.parse("2030-01-01T00:00:00Z")))
    }

    @Test
    fun `only transient statuses retry once and discard sensitive error bodies`() {
        for (status in listOf(400, 401, 403, 408, 429, 500, 502, 503, 504)) {
            val calls = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                calls.incrementAndGet()
                exchange.responseHeaders.add("Retry-After", "0")
                val bytes = "secret-provider-body".toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val error = assertThrows(ProviderFailure::class.java) {
                    ProviderHttp.client("http://127.0.0.1:${server.address.port}").get().retrieve()
                        .bodyToMono(String::class.java).providerCall().block()
                }
                assertEquals(if (status in setOf(408,429,502,503,504)) 2 else 1, calls.get())
                assertFalse(error.toString().contains("secret-provider-body"))
                assertNull(error.cause)
                assertEquals(status, error.status)
            } finally { server.stop(0) }
        }
    }

    @Test
    fun `deadline cancels work and cancellation is preserved`() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        StepVerifier.withVirtualTime { Mono.never<String>().doOnCancel { cancelled.set(true) }.providerCall(1) }
            .thenAwait(Duration.ofSeconds(1))
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.TIMEOUT }.verify()
        assertTrue(cancelled.get())
        val cancellation = CancellationException()
        assertSame(cancellation, providerError(cancellation))
        StepVerifier.create(Mono.error<String>(cancellation).providerCall()).expectError(CancellationException::class.java).verify()
    }

    @Test
    fun `empty successful response is not success`() {
        StepVerifier.create(Mono.empty<String>().providerCall())
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.INVALID_RESPONSE }.verify()
    }

    @Test
    fun `retry after must fit the enclosing operation without waiting`() {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            calls.incrementAndGet()
            exchange.responseHeaders.add("Retry-After", "2")
            exchange.sendResponseHeaders(429, -1)
            exchange.close()
        }
        server.start()
        try {
            val error = assertThrows(ProviderFailure::class.java) {
                ProviderHttp.client("http://127.0.0.1:${server.address.port}").get().retrieve()
                    .bodyToMono(String::class.java).providerCall(30).operationDeadline(1).block()
            }
            // A timeout would indicate we slept until the enclosing budget expired.
            assertEquals(ProviderFailureReason.UNAVAILABLE, error.reason)
            assertEquals(1, calls.get())
        } finally { server.stop(0) }
    }

    @Test
    fun `outer expensive operation deadline includes database work before provider start`() {
        val coordinator = com.duit.ratelimit.RateLimitCoordinator(
            com.duit.ratelimit.RateLimitProperties(), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(), java.time.Clock.systemUTC()
        )
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        StepVerifier.withVirtualTime {
            coordinator.protect("receipt-processing", com.duit.ratelimit.RateLimitSubject("user", "test")) {
                Mono.delay(Duration.ofSeconds(100)).then(Mono.never<String>().doOnCancel { cancelled.set(true) })
            }
        }.thenAwait(Duration.ofSeconds(110))
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.TIMEOUT }.verify()
        assertTrue(cancelled.get())
    }

    @Test
    fun `a field the provider added later does not fail the call`() {
        // Google added reply fields that broke Gmail connect on staging; this keeps that fixed.
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = """{"known":"kept","addedLater":{"nested":true}}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val reply = ProviderHttp.client("http://127.0.0.1:${server.address.port}").get().retrieve()
                .bodyToMono(KnownReply::class.java).providerCall().block()
            assertEquals(KnownReply("kept"), reply)
        } finally { server.stop(0) }
    }

    @Test
    fun `registry normalizes and rejects duplicate names`() {
        assertEquals(" Gemini ", providerRegistry(listOf(" Gemini ")) { it }["gemini"])
        assertThrows(IllegalArgumentException::class.java) { providerRegistry(listOf("qwen", " QWEN ")) { it } }
    }
}

data class KnownReply(val known: String)
