package com.duit.ratelimit

import com.duit.auth.JwtService
import com.duit.auth.ValidatedAccessToken
import com.duit.privacy.DeletionMarkerStore
import com.ninjasquad.springmockk.MockkBean
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient
import reactor.core.publisher.Mono
import java.time.Instant
import java.time.Duration
import java.util.UUID

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.rate-limit.enabled=true",
    "app.rate-limit.key-secret=security-chain-test-key-at-least-thirty-two-bytes"
])
@AutoConfigureWebTestClient
class RateLimitSecurityChainIntegrationTest {
    private val firstUserId = UUID.fromString("00000000-0000-4000-8000-000000000001")

    @Autowired private lateinit var client: WebTestClient
    @MockkBean private lateinit var jwtService: JwtService
    @MockkBean private lateinit var deletionMarkerStore: DeletionMarkerStore
    @MockkBean private lateinit var store: RateLimitStore
    @Autowired private lateinit var identityHasher: RateLimitIdentityHasher

    @BeforeEach
    fun prepare() {
        clearMocks(store)
        every { jwtService.validateAccessToken("valid-token") } returns ValidatedAccessToken(
            firstUserId, "chain-test",
            Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2030-01-01T00:00:00Z"),
            Instant.parse("2030-01-01T00:00:30Z")
        )
        coEvery { jwtService.isTokenBlocked(match { it.jti == "chain-test" }) } returns false
        every { deletionMarkerStore.isMarked(any()) } returns Mono.just(false)
    }

    private fun upload() = MultipartBodyBuilder().apply {
        part("file", object : ByteArrayResource(byteArrayOf(1, 2, 3)) {
            override fun getFilename() = "invalid.png"
        }).contentType(MediaType.IMAGE_PNG)
    }.build()

    @Test
    fun `authenticated upload receives permit before controller validates image`() {
        every { store.consumeToken(any(), any()) } returns Mono.just(StoreRateDecision(true, 5, Duration.ZERO, Instant.now()))
        client.post().uri("/receipt/upload").headers { it.setBearerAuth("valid-token") }
            .contentType(MediaType.MULTIPART_FORM_DATA).bodyValue(upload()).exchange()
            .expectStatus().isEqualTo(422)
            .expectBody().jsonPath("$.error.code").isEqualTo("ERR_RECEIPT_001")
        verify(exactly = 1) { store.consumeToken(any(), any()) }
    }

    @Test
    fun `denied upload remains rejected before image validation`() {
        every { store.consumeToken(any(), any()) } returns Mono.just(StoreRateDecision(false, 0, Duration.ofSeconds(60), Instant.now().plusSeconds(60)))
        client.post().uri("/receipt/upload").headers { it.setBearerAuth("valid-token") }
            .contentType(MediaType.MULTIPART_FORM_DATA).bodyValue(upload()).exchange()
            .expectStatus().isEqualTo(429)
        verify(exactly = 1) { store.consumeToken(any(), any()) }
    }

    @Test
    fun `authenticated fallback sees principal before handler validation`() {
        every { store.consumeToken(any(), any()) } returns Mono.just(StoreRateDecision(true, 119, Duration.ZERO, Instant.now()))
        client.get().uri("/transactions?limit=0").headers { it.setBearerAuth("valid-token") }
            .exchange().expectStatus().isBadRequest
        val firstKey = identityHasher.redisIdentity(
            RateLimitPolicyNames.AUTHENTICATED_FALLBACK,
            RateLimitSubject(RateLimitSubjectTypes.USER, firstUserId.toString())
        )
        val secondKey = identityHasher.redisIdentity(
            RateLimitPolicyNames.AUTHENTICATED_FALLBACK,
            RateLimitSubject(RateLimitSubjectTypes.USER, "00000000-0000-4000-8000-000000000002")
        )
        assertNotEquals(firstKey, secondKey)
        verify(exactly = 1) {
            store.consumeToken(firstKey, any())
        }
    }
}
