package com.duit.receipt

import com.duit.provider.*
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class GeminiReliabilityTest {
    private val mapper = jacksonObjectMapper()
    private fun exercise(responses: List<Pair<Int, String>>, retryAfter: String? = null, check: (GeminiAiExtractionProvider, AtomicInteger) -> Unit) {
        val count = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            assertNull(exchange.requestURI.query)
            assertEquals("secret-test-key", exchange.requestHeaders.getFirst("x-goog-api-key"))
            val (status, body) = responses[minOf(count.getAndIncrement(), responses.lastIndex)]
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (retryAfter != null) exchange.responseHeaders.add("Retry-After", retryAfter)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { check(GeminiAiExtractionProvider(GeminiJsonTransport("secret-test-key", "http://127.0.0.1:${server.address.port}", "test", mapper, 1), mapper), count) }
        finally { server.stop(0) }
    }
    private fun content(value: String) = mapper.writeValueAsString(mapOf("candidates" to listOf(mapOf("finishReason" to "STOP", "content" to mapOf("parts" to listOf(mapOf("text" to value)))))))
    @Test
    fun `malformed successful response never causes transport retry`() {
        for (body in listOf("not-json", "{}", "{\"candidates\":[]}")) exercise(listOf(200 to body)) { provider, calls ->
            assertThrows(ProviderFailure::class.java) { runBlocking { provider.extract("Receipt", 0.9) } }
            assertEquals(1, calls.get())
        }
    }
    @Test
    fun `JSON repair is separate and bounded to one generation`() {
        exercise(listOf(200 to content("invalid"))) { provider, calls ->
            assertThrows(ProviderFailure::class.java) { runBlocking { provider.extract("Receipt", 0.9) } }
            assertEquals(2, calls.get())
        }
    }
    @Test
    fun `financial validation does not request JSON repair`() {
        exercise(listOf(200 to content("{\"items\":[{\"quantity\":0,\"price\":1}],\"total_amount\":1}"))) { provider, calls ->
            assertThrows(ProviderFailure::class.java) { runBlocking { provider.extract("Receipt", 0.9) } }
            assertEquals(1, calls.get())
        }
    }
    @Test
    fun `long retry after and authentication errors fail without replay`() {
        for (status in listOf(400,401,403,429,503)) exercise(listOf(status to "secret upstream body"), "120") { provider, calls ->
            val error = assertThrows(ProviderFailure::class.java) { runBlocking { provider.extract("Receipt", 0.9) } }
            assertFalse(error.toString().contains("secret"))
            assertEquals(1, calls.get())
        }
    }
    @Test
    fun `whole operation deadline cancels suspended provider work`() = runBlocking {
        var cancelled = false
        val error = assertThrows(ProviderFailure::class.java) {
            runBlocking { providerBudget<String>(1) { try { delay(5000); "never" } finally { cancelled = true } } }
        }
        assertEquals(ProviderFailureReason.TIMEOUT, error.reason)
        assertTrue(cancelled)
        val job = launch { providerBudget<String>(5) { delay(5000); "never" } }
        yield(); job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }
}
