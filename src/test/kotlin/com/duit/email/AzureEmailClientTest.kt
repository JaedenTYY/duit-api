package com.duit.email

import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import reactor.test.StepVerifier
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AzureEmailClientTest {
    private val key = ByteArray(32) { it.toByte() }
    private val clock = Clock.fixed(Instant.parse("2027-01-07T04:05:06Z"), ZoneOffset.UTC)
    private val message = EmailMessage("person@example.test", "Subject", "Plain", "<p>Html</p>")

    private fun client(endpoint: String) =
        AzureEmailClient(endpoint, Base64.getEncoder().encodeToString(key), "DoNotReply@example.test", clock)

    private fun withServer(status: Int, onRequest: (HttpExchange, ByteArray) -> Unit, test: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            onRequest(exchange, exchange.requestBody.readAllBytes())
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        try { test("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    @Test
    fun `signs the exact request Azure receives`() {
        val base64 = Base64.getEncoder()
        lateinit var expected: String
        lateinit var headers: Map<String, String?>
        lateinit var body: ByteArray
        lateinit var target: String
        withServer(202, { exchange, bytes ->
            body = bytes
            target = exchange.requestURI.toString()
            headers = listOf("Host", "x-ms-date", "x-ms-content-sha256", "Authorization")
                .associateWith { exchange.requestHeaders.getFirst(it) }
        }) { endpoint ->
            StepVerifier.create(client("$endpoint/").send(message)).verifyComplete()
            val hash = base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
            val signed = "POST\n$target\n${headers["x-ms-date"]};${headers["Host"]};$hash"
            expected = base64.encodeToString(
                Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(signed.toByteArray())
            )
            assertEquals(hash, headers["x-ms-content-sha256"])
        }
        assertEquals("/emails:send?api-version=2023-03-31", target)
        assertEquals("Thu, 07 Jan 2027 04:05:06 GMT", headers["x-ms-date"])
        assertEquals(
            "HMAC-SHA256 SignedHeaders=x-ms-date;host;x-ms-content-sha256&Signature=$expected",
            headers["Authorization"]
        )
        val json = jacksonObjectMapper().readTree(body)
        assertEquals("DoNotReply@example.test", json["senderAddress"].asText())
        assertEquals("person@example.test", json["recipients"]["to"][0]["address"].asText())
        assertEquals("Plain", json["content"]["plainText"].asText())
    }

    @Test
    fun `a failed send is not repeated`() {
        val calls = AtomicInteger()
        withServer(503, { _, _ -> calls.incrementAndGet() }) { endpoint ->
            StepVerifier.create(client(endpoint).send(message)).verifyError(ProviderFailure::class.java)
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun `is off without settings and refuses half of them`() {
        val off = AzureEmailClient("", "", "", clock)
        assertFalse(off.enabled)
        StepVerifier.create(off.send(message))
            .verifyErrorMatches { it is ProviderFailure && it.reason == ProviderFailureReason.CONFIGURATION }
        assertThrows<IllegalArgumentException> { AzureEmailClient("https://example.test", "", "a@example.test", clock) }
    }
}
