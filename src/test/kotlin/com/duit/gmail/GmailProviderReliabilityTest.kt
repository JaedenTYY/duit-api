package com.duit.gmail

import com.duit.provider.*
import com.sun.net.httpserver.HttpServer
import io.mockk.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class GmailProviderReliabilityTest {
    @Test
    fun `OAuth exchange and refresh are not replayed on throttle and secrets are sanitized`() {
        val count = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            count.incrementAndGet()
            assertNull(exchange.requestURI.query)
            val body = "sensitive-client-secret-access-refresh-token".toByteArray()
            exchange.sendResponseHeaders(429, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val client = GoogleGmailOAuthClient("client", "secret", "https://callback.test", url, url)
            for (operation in listOf(client.exchangeCode("code").then(), client.refreshAccessToken("refresh").then())) {
                val error = assertThrows(ProviderFailure::class.java) { operation.block() }
                assertFalse(error.toString().contains("sensitive"))
                assertNull(error.cause)
            }
            assertEquals(2, count.get())
        } finally { server.stop(0) }
    }
    @Test
    fun `whole sync absolute deadline cancels provider and does not insert`() {
        val repository = mockk<GmailRepository>()
        val messages = mockk<GmailMessageProviderService>()
        val parsing = mockk<EmailReceiptParsingService>()
        val persistence = mockk<GmailExtractionPersistenceService>()
        val guard = mockk<com.duit.privacy.DeletionGuard>()
        val userId = java.util.UUID.randomUUID()
        val connection = mockk<GmailConnection>()
        every { messages.providerName } returns "google"
        every { connection.encryptedRefreshToken } returns "encrypted-test-value"
        every { connection.status } returns GmailConnectionStatus.connected
        every { guard.ensureActive(userId) } returns Mono.empty()
        every { repository.findConnection(userId) } returns Mono.just(connection)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        every { messages.messages(connection) } returns reactor.core.publisher.Flux.never<GmailMessage>().doOnCancel { cancelled.set(true) }
        val service = GmailSyncService(repository, messages, parsing, mockk(), persistence, guard)
        StepVerifier.withVirtualTime { service.sync(userId) }
            .thenAwait(Duration.ofSeconds(240))
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.TIMEOUT }.verify()
        assertTrue(cancelled.get())
        verify { persistence wasNot Called }
    }
}
