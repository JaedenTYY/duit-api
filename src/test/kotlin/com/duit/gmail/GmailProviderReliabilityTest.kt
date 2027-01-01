package com.duit.gmail

import com.duit.privacy.grantedConsents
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
    fun `only Google ending the access asks for a reconnect, not a wrong server secret`() {
        for ((status, ended) in listOf(400 to true, 401 to false)) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { it.sendResponseHeaders(status, -1); it.close() }
            server.start()
            try {
                val url = "http://127.0.0.1:${server.address.port}"
                val client = GoogleGmailOAuthClient("client", "secret", "https://callback.test", url, url)
                val error = assertThrows(GmailConnectionException::class.java) { client.refreshAccessToken("refresh").block() }
                assertEquals(ended, error is GmailReconnectException)
            } finally { server.stop(0) }
        }
    }
    @Test
    fun `Google replies with fields Duit does not use still connect and read mail`() {
        val mail = java.util.Base64.getUrlEncoder().encodeToString("Total paid: RM 20.50".toByteArray())
        val replies = mapOf(
            "/token" to """{"access_token":"access","expires_in":3599,"refresh_token":"refresh",
                "scope":"$GMAIL_READONLY_SCOPE","token_type":"Bearer","refresh_token_expires_in":604799}""",
            "/gmail/v1/users/me/profile" to """{"emailAddress":"mailbox@example.test","messagesTotal":1,"threadsTotal":1,"historyId":"9"}""",
            "/gmail/v1/users/me/messages" to """{"messages":[{"id":"m1","threadId":"t1"}],"resultSizeEstimate":1}""",
            "/gmail/v1/users/me/messages/m1" to """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"snippet":"s","historyId":"9",
                "internalDate":"1796118120000","sizeEstimate":900,"payload":{"partId":"","mimeType":"multipart/alternative","filename":"",
                "headers":[{"name":"From","value":"shop@example.test"},{"name":"Subject","value":"Receipt"}],"body":{"size":0},
                "parts":[{"partId":"0","mimeType":"text/plain","filename":"","headers":[],"body":{"size":20,"data":"$mail"}}]}}"""
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = replies.getValue(exchange.requestURI.path).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val client = GoogleGmailOAuthClient("client", "secret", "https://callback.test", url, url)
            assertEquals("refresh", client.exchangeCode("code").block()!!.refreshToken)
            assertEquals("mailbox@example.test", client.providerEmail("access").block())

            val encryption = mockk<GmailTokenEncryptionService> { every { decrypt("encrypted") } returns "refresh" }
            val connection = mockk<GmailConnection> { every { encryptedRefreshToken } returns "encrypted" }
            val message = GoogleGmailMessageProvider(client, encryption, url).messages(connection).single().block()!!
            assertEquals("Receipt", message.subject)
            assertEquals("Total paid: RM 20.50", message.body)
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
        val service = GmailSyncService(repository, messages, parsing, mockk(), persistence, guard, grantedConsents())
        StepVerifier.withVirtualTime { service.sync(userId) }
            .thenAwait(Duration.ofSeconds(240))
            .expectErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.TIMEOUT }.verify()
        assertTrue(cancelled.get())
        verify { persistence wasNot Called }
    }
}
