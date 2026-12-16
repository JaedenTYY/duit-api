package com.duit.provider

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.OAuth2Credentials
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.Date
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText

class VertexAiAccessTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `approved file-only external account configuration loads and fixes Vertex routing`(@TempDir dir: Path) {
        val file = dir.resolve("wif.json")
        file.writeText(profile())
        val vertex = VertexAiAccess("example-project", "global", "gemini-3.5-flash-lite", file.toString(), mapper)
        assertEquals("https://aiplatform.googleapis.com", vertex.baseUrl)
        assertEquals("/v1/projects/example-project/locations/global/publishers/google/models/gemini-3.5-flash-lite:generateContent", vertex.path)
        val regional = VertexAiAccess("example-project", "asia-southeast1", "model-id", file.toString(), mapper)
        assertEquals("https://asia-southeast1-aiplatform.googleapis.com", regional.baseUrl)
    }

    @Test
    fun `untrusted credential sources and endpoints are rejected without disclosing input`(@TempDir dir: Path) {
        val file = dir.resolve("wif.json")
        for (invalid in listOf(profile(source = """{"url":"http://example.test/private"}"""),
            profile(source = """{"file":"/other/secret"}"""), profile(sts = "https://example.test/token"),
            profile().replace("https://sts.googleapis.com/v1/introspect", "https://example.test/introspect"),
            profile() + "{}", profile().replace("\"type\":", """"type":"external_account","type":"""))) {
            file.writeText(invalid)
            val error = assertThrows(IllegalArgumentException::class.java) {
                loadVertexCredentials(file.toString(), mapper)
            }
            assertFalse(error.message!!.contains("example.test"))
            assertNull(error.cause)
        }
    }

    @Test
    fun `expired Google token refreshes while valid token is reused`() {
        val refresh = AtomicInteger()
        val credentials = object : OAuth2Credentials(AccessToken("expired-fixture", Date(0))) {
            override fun refreshAccessToken(): AccessToken {
                refresh.incrementAndGet()
                return AccessToken("fresh-fixture", Date(System.currentTimeMillis() + 3_600_000))
            }
        }
        repeat(2) { StepVerifier.create(refreshedVertexToken(credentials)).expectNext("fresh-fixture").verifyComplete() }
        assertEquals(1, refresh.get())
    }

    @Test
    fun `token exchange failures are sanitized and prevent generation`() {
        val credentials = object : OAuth2Credentials(AccessToken("expired-fixture", Date(0))) {
            override fun refreshAccessToken(): AccessToken = throw IOException("synthetic secret detail")
        }
        StepVerifier.create(refreshedVertexToken(credentials)).expectErrorSatisfies {
            val error = it as ProviderFailure
            assertEquals(ProviderFailureReason.REAUTH_REQUIRED, error.reason)
            assertNull(error.cause)
            assertFalse(error.message!!.contains("secret"))
        }.verify()
    }

    @Test
    fun `Vertex uses bearer authentication only and records safe usage and failure labels`() {
        val requests = LinkedBlockingQueue<List<String?>>()
        val status = AtomicInteger(200)
        val route = "/v1/projects/example-project/locations/global/publishers/google/models/gemini-3.5-flash-lite:generateContent"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            val config = request.requestBody.use { mapper.readTree(it) }.path("generationConfig")
            requests.add(listOf(request.requestURI.toString(), request.requestHeaders.getFirst("Authorization"),
                request.requestHeaders.getFirst("x-goog-api-key"), config.path("thinkingConfig").path("thinkingLevel").textValue(),
                config.get("temperature")?.toString(), config.path("responseMimeType").textValue()))
            val body = """{"candidates":[{"content":{"parts":[{"text":"ignored","thought":true},{"text":"{}"}]},"finishReason":"STOP"}],
                "usageMetadata":{"promptTokenCount":23,"candidatesTokenCount":33,"totalTokenCount":56}}""".toByteArray()
            request.responseHeaders.add("Retry-After", "120")
            request.sendResponseHeaders(status.get(), body.size.toLong())
            request.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val vertex = mockk<VertexAiAccess> {
                every { baseUrl } returns "http://127.0.0.1:${server.address.port}"
                every { path } returns route
                every { model } returns "gemini-3.5-flash-lite"
                every { token() } returns Mono.just("synthetic-oauth")
            }
            val transport = GeminiJsonTransport("unused-key", "https://example.test", "unused", mapper, 2, vertex)
            val registry = SimpleMeterRegistry()
            try {
                val metrics = ProviderMetrics(registry)
                fun generate() = metrics.observeMono(ProviderOperation.STATEMENT, "gemini") {
                    transport.generate("synthetic system", "synthetic statement", 32768)
                }.block(Duration.ofSeconds(3))
                assertEquals("{}", generate())
                assertEquals(listOf(route, "Bearer synthetic-oauth", null, "MINIMAL", null, "application/json"), requests.remove())
                assertEquals(56.0, registry.get("duit.gemini.tokens").tags("operation", "statement", "transport", "vertex", "kind", "total").counter().count())
                for (expectedStatus in listOf(401, 403, 429, 503)) {
                    status.set(expectedStatus)
                    assertEquals(expectedStatus, assertThrows(ProviderFailure::class.java) { generate() }.status)
                    assertEquals(1.0, registry.get("duit.gemini.failures").tags("transport", "vertex", "http_status", expectedStatus.toString())
                        .counter().count())
                }
            } finally {
                registry.close()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun profile(source: String = """{"file":"$VERTEX_SUBJECT_FILE","format":{"type":"text"}}""",
                        sts: String = "https://sts.googleapis.com/v1/token") = """
        {"type":"external_account","audience":"//iam.googleapis.com/projects/12345/locations/global/workloadIdentityPools/test-pool/providers/test-provider",
         "subject_token_type":"urn:ietf:params:oauth:token-type:jwt","token_url":"$sts",
         "token_info_url":"https://sts.googleapis.com/v1/introspect","universe_domain":"googleapis.com","credential_source":$source}
    """.trimIndent()
}
