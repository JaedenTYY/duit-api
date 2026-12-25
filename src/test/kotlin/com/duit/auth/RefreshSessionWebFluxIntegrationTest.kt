package com.duit.auth

import com.duit.common.RequestCorrelation
import com.duit.user.User
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.coVerify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.Date
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import com.duit.privacy.AccountDeletionCounts
import com.duit.privacy.AccountDeletionService
import com.duit.privacy.DeletionMarkerStore
import com.duit.privacy.PrivacyExportArchive
import com.duit.privacy.PrivacyExportService
import com.duit.privacy.PrivacyPostCommitException
import com.duit.privacy.PrivacyReauthenticationException
import com.duit.privacy.PrivacyReauthenticationService
import io.mockk.every
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.nio.file.Path
import com.duit.gmail.GmailConnectionService
import com.duit.gmail.GmailDisconnectRequest
import com.duit.gmail.GmailDisconnectResponse

@AutoConfigureWebTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "CORS_ALLOWED_ORIGINS=http://localhost:3000",
        "app.auth-session.allowed-origins[0]=http://localhost:3000"
    ]
)
@ActiveProfiles("test")
class RefreshSessionWebFluxIntegrationTest {
    @Autowired
    private lateinit var client: WebTestClient

    @MockkBean
    private lateinit var authService: AuthService

    @MockkBean
    private lateinit var passwordResetService: PasswordResetService

    @MockkBean(relaxUnitFun = true)
    private lateinit var accountAccess: AccountAccessService

    @MockkBean
    private lateinit var jwtService: JwtService

    @MockkBean
    private lateinit var deletionMarkerStore: DeletionMarkerStore

    @MockkBean
    private lateinit var exportService: PrivacyExportService

    @MockkBean
    private lateinit var reauthenticationService: PrivacyReauthenticationService

    @MockkBean
    private lateinit var accountDeletionService: AccountDeletionService

    @MockkBean
    private lateinit var gmailConnectionService: GmailConnectionService

    @Autowired
    private lateinit var corsConfigurationSource: CorsConfigurationSource

    private val userId = UUID.fromString("65e47b1f-05c8-4818-941b-641872b3897b")
    private val refreshRequestId = UUID.fromString("018f86a7-4b3c-7d2a-8b20-4fb94f77c921")

    @BeforeEach
    fun setUp() {
        coEvery { authService.login(any()) } returns session("login-refresh")
        coEvery { authService.register(any()) } returns session("register-refresh")
        coEvery { authService.refresh("original-refresh", refreshRequestId) } returns
            session("successor-refresh")
        coEvery { authService.logout(any(), any()) } returns Unit
        every { jwtService.validateAccessToken(PRIVACY_ACCESS_TOKEN) } returns ValidatedAccessToken(
            userId = userId,
            jti = "privacy-access-jti",
            issuedAt = Instant.now().minusSeconds(60),
            expiresAt = Instant.now().plusSeconds(900),
            acceptedUntil = Instant.now().plusSeconds(930)
        )
        coEvery { jwtService.isTokenBlocked(match { it.jti == "privacy-access-jti" }) } returns false
        every { deletionMarkerStore.isMarked(any()) } returns Mono.just(false)
        every { reauthenticationService.requirePasswordReactive(userId, any()) } returns Mono.just(
            User(
                id = userId,
                email = "user@example.test",
                passwordHash = "not-returned",
                fullName = "Example User"
            )
        )
        every { exportService.create(userId) } returns Mono.just(
            PrivacyExportArchive(Path.of("/tmp/unused-test-export.zip"), "duit-personal-data.zip")
        )
        every { exportService.streamAndDelete(any(), any()) } returns Flux.just(
            DefaultDataBufferFactory.sharedInstance.wrap("PK-test-zip".toByteArray())
        )
        coEvery { accountDeletionService.delete(userId, any(), any()) } returns
            AccountDeletionCounts(1, 1, 1, 1, 1)
        every { gmailConnectionService.disconnect(userId, any()) } returns
            Mono.just(GmailDisconnectResponse(disconnected = true))
    }

    @Test
    fun `login sets host-scoped HttpOnly refresh cookie without returning it in JSON`() {
        val result = client.post()
            .uri("/auth/login")
            .bodyValue(mapOf("email" to "user@example.test", "password" to "password-value"))
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        val cookie = requireNotNull(result.responseCookies["duit-refresh"]?.firstOrNull())
        assertThat(cookie.isHttpOnly).isTrue()
        assertThat(cookie.isSecure).isFalse()
        assertThat(cookie.path).isEqualTo("/")
        assertThat(cookie.sameSite).isEqualTo("Lax")
        assertThat(body(result)).contains("access-token").doesNotContain("login-refresh")
    }

    @Test
    fun `password reset works signed out and rejects a used link or short password`() {
        every { passwordResetService.requestLink("person@example.test") } returns Unit
        every { passwordResetService.notifyChanged("person@example.test") } returns Unit
        coEvery { passwordResetService.reset("good", "new password") } returns "person@example.test"
        coEvery { passwordResetService.reset("used", "new password") } throws InvalidResetLinkException()
        fun post(path: String, body: Map<String, String>) =
            client.post().uri("/auth/password-reset/$path").bodyValue(body).exchange()

        post("request", mapOf("email" to " Person@Example.Test ")).expectStatus().isAccepted
        post("request", mapOf("email" to "not an email")).expectStatus().isBadRequest
        post("confirm", mapOf("token" to "good", "password" to "new password")).expectStatus().isOk
            .expectHeader().doesNotExist("Set-Cookie")
        post("confirm", mapOf("token" to "good", "password" to "short")).expectStatus().isBadRequest
            .expectBody().jsonPath("$.error.code").isEqualTo("ERR_VALIDATION_001")
        post("confirm", mapOf("token" to "used", "password" to "new password")).expectStatus().isBadRequest
            .expectBody().jsonPath("$.error.code").isEqualTo("ERR_AUTH_RESET_LINK_400")
        io.mockk.verify(exactly = 1) { passwordResetService.notifyChanged(any()) }
    }

    @Test
    fun `refresh succeeds without access token when CSRF and origin are valid`() {
        val csrf = csrf()
        val requestId = UUID.fromString("d5db3e60-b3e5-4317-99fb-28fa2f265175")
        val result = client.post()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .header(AuthController.REFRESH_REQUEST_ID_HEADER, refreshRequestId.toString())
            .header(RequestCorrelation.HEADER_NAME, requestId.toString())
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        val responseRefresh = requireNotNull(
            result.responseCookies["duit-refresh"]?.firstOrNull()
        )
        assertThat(responseRefresh.value).isEqualTo("successor-refresh")
        assertThat(body(result)).doesNotContain("successor-refresh")
        assertThat(result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME))
            .isEqualTo(requestId.toString())
        assertThat(body(result)).contains(requestId.toString())
        coVerify(exactly = 1) { authService.refresh("original-refresh", refreshRequestId) }
    }

    @Test
    fun `refresh rejects missing or mismatched CSRF and unapproved origin with correlated envelopes`() {
        val csrf = csrf()
        val missingCsrf = client.post()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(AuthController.REFRESH_REQUEST_ID_HEADER, refreshRequestId.toString())
            .cookie("duit-refresh", "original-refresh")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .returnResult()
        val deniedOrigin = client.post()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, "https://attacker.example")
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .header(AuthController.REFRESH_REQUEST_ID_HEADER, refreshRequestId.toString())
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .returnResult()
        val mismatchedCsrf = client.post()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, "${csrf.token}-tampered")
            .header(AuthController.REFRESH_REQUEST_ID_HEADER, refreshRequestId.toString())
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .returnResult()

        assertCorrelated(missingCsrf, "ERR_AUTH_CSRF_403")
        assertCorrelated(deniedOrigin, "ERR_AUTH_ORIGIN_403")
        assertCorrelated(mismatchedCsrf, "ERR_AUTH_CSRF_403")
        coVerify(exactly = 0) { authService.refresh(any(), any()) }
    }

    @Test
    fun `invalid refresh state returns one safe correlated envelope`() {
        coEvery {
            authService.refresh("unknown-refresh", refreshRequestId)
        } throws InvalidRefreshSessionException(RefreshFailureReason.REPLAY)
        val csrf = csrf()
        val result = client.post()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .header(AuthController.REFRESH_REQUEST_ID_HEADER, refreshRequestId.toString())
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "unknown-refresh")
            .exchange()
            .expectStatus().isUnauthorized
            .expectBody()
            .returnResult()

        val requestId = requireNotNull(
            result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME)
        )
        assertThat(body(result))
            .contains("\"code\":\"ERR_AUTH_REFRESH_401\"")
            .contains("Session unavailable. Please sign in again.")
            .contains(requestId)
            .doesNotContain("REPLAY")
            .doesNotContain("unknown-refresh")
    }

    @Test
    fun `logout works after access expiry and clears cookies with matching scope`() {
        val csrf = csrf()
        val result = client.post()
            .uri("/auth/logout")
            .header(HttpHeaders.REFERER, "$ALLOWED_ORIGIN/app")
            .header(HttpHeaders.AUTHORIZATION, "Bearer ${expiredAccessToken()}")
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        val refresh = requireNotNull(result.responseCookies["duit-refresh"]?.firstOrNull())
        val csrfCookie = requireNotNull(
            result.responseCookies[RefreshCookieManager.CSRF_COOKIE_NAME]?.firstOrNull()
        )
        assertThat(refresh.maxAge.seconds).isZero()
        assertThat(refresh.path).isEqualTo("/")
        assertThat(refresh.isHttpOnly).isTrue()
        assertThat(csrfCookie.maxAge.seconds).isZero()
        assertThat(body(result)).contains("Logged out successfully")
        coVerify(exactly = 1) { authService.logout("original-refresh", null) }
    }

    @Test
    fun `credentialed refresh preflight permits only the configured origin and headers`() {
        val cors = requireNotNull(
            corsConfigurationSource.getCorsConfiguration(
                MockServerWebExchange.from(
                    MockServerHttpRequest.options("/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .build()
                )
            )
        )
        assertThat(cors.checkOrigin(ALLOWED_ORIGIN)).isEqualTo(ALLOWED_ORIGIN)
        assertThat(cors.checkHttpMethod(org.springframework.http.HttpMethod.POST))
            .contains(org.springframework.http.HttpMethod.POST)
        assertThat(
            cors.checkHeaders(
                listOf(
                    RefreshCookieManager.CSRF_HEADER_NAME,
                    AuthController.REFRESH_REQUEST_ID_HEADER
                )
            )
        ).containsExactlyInAnyOrder(
            RefreshCookieManager.CSRF_HEADER_NAME,
            AuthController.REFRESH_REQUEST_ID_HEADER
        )

        client.options()
            .uri("/auth/refresh")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .header(
                HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS,
                "${RefreshCookieManager.CSRF_HEADER_NAME},${AuthController.REFRESH_REQUEST_ID_HEADER}"
            )
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN)
            .expectHeader().value(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS) { headers ->
                assertThat(headers.lowercase()).contains(
                    RefreshCookieManager.CSRF_HEADER_NAME.lowercase(),
                    AuthController.REFRESH_REQUEST_ID_HEADER.lowercase()
                )
            }
            .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true")
    }

    @Test
    fun `privacy export requires bearer CSRF and approved origin and returns no-store ZIP`() {
        val csrf = csrf()
        client.post()
            .uri("/privacy/export")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .bodyValue(mapOf("currentPassword" to "password"))
            .exchange()
            .expectStatus().isUnauthorized

        client.post()
            .uri("/privacy/export")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .bodyValue(mapOf("currentPassword" to "password"))
            .exchange()
            .expectStatus().isForbidden

        val result = client.post()
            .uri("/privacy/export")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .bodyValue(mapOf("currentPassword" to "password"))
            .exchange()
            .expectStatus().isOk
            .expectHeader().contentType("application/zip")
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals(HttpHeaders.PRAGMA, "no-cache")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody()
            .returnResult()

        assertThat(body(result)).isEqualTo("PK-test-zip")
        assertThat(result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME)).isNotBlank()
    }

    @Test
    fun `privacy export password failure is a correlated JSON envelope before response commitment`() {
        every {
            reauthenticationService.requirePasswordReactive(userId, "wrong-password")
        } returns Mono.error(PrivacyReauthenticationException())
        val csrf = csrf()
        val result = client.post()
            .uri("/privacy/export")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .bodyValue(mapOf("currentPassword" to "wrong-password"))
            .exchange()
            .expectStatus().isForbidden
            .expectHeader().contentTypeCompatibleWith("application/json")
            .expectBody()
            .returnResult()

        val requestId = requireNotNull(result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME))
        assertThat(body(result)).contains("ERR_PRIVACY_REAUTH_403").contains(requestId)
    }

    @Test
    fun `account deletion requires origin and CSRF then clears session cookies without logout`() {
        val csrf = csrf()
        val result = client.post()
            .uri("/privacy/delete-account")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.REFERER, "$ALLOWED_ORIGIN/settings/privacy")
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .bodyValue(
                mapOf(
                    "currentPassword" to "password",
                    "confirmationPhrase" to "DELETE MY ACCOUNT"
                )
            )
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()

        assertThat(result.responseCookies["duit-refresh"]?.firstOrNull()?.maxAge?.seconds).isZero()
        assertThat(result.responseCookies[RefreshCookieManager.CSRF_COOKIE_NAME]?.firstOrNull()?.maxAge?.seconds).isZero()
        coVerify(exactly = 1) {
            accountDeletionService.delete(userId, "password", "DELETE MY ACCOUNT")
        }
        coVerify(exactly = 0) { authService.logout(any(), any()) }
    }

    @Test
    fun `post-commit deletion failure still clears browser session cookies`() {
        coEvery { accountDeletionService.delete(userId, any(), any()) } throws
            PrivacyPostCommitException(IllegalStateException("session cleanup failed"))
        val csrf = csrf()

        val result = client.post()
            .uri("/privacy/delete-account")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .cookie("duit-refresh", "original-refresh")
            .bodyValue(
                mapOf(
                    "currentPassword" to "password",
                    "confirmationPhrase" to "DELETE MY ACCOUNT"
                )
            )
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            .expectBody()
            .returnResult()

        assertThat(result.responseCookies["duit-refresh"]?.firstOrNull()?.maxAge?.seconds).isZero()
        assertThat(result.responseCookies[RefreshCookieManager.CSRF_COOKIE_NAME]?.firstOrNull()?.maxAge?.seconds).isZero()
        assertThat(body(result)).contains("ERR_PRIVACY_SERVICE_503")
    }

    @Test
    fun `deletion marker rejects an otherwise valid outstanding access token`() {
        every { deletionMarkerStore.isMarked(userId) } returns Mono.just(true)

        client.get()
            .uri("/transactions")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .exchange()
            .expectStatus().isUnauthorized
    }

    @Test
    fun `destructive Gmail disconnect requires CSRF and approved origin while OPTIONS remains functional`() {
        val csrf = csrf()
        client.method(org.springframework.http.HttpMethod.DELETE)
            .uri("/gmail/disconnect")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .bodyValue(GmailDisconnectRequest(deleteExtractions = true))
            .exchange()
            .expectStatus().isForbidden

        client.method(org.springframework.http.HttpMethod.DELETE)
            .uri("/gmail/disconnect")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, "https://attacker.example")
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .bodyValue(GmailDisconnectRequest(deleteExtractions = true))
            .exchange()
            .expectStatus().isForbidden

        client.method(org.springframework.http.HttpMethod.DELETE)
            .uri("/gmail/disconnect")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $PRIVACY_ACCESS_TOKEN")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(RefreshCookieManager.CSRF_HEADER_NAME, csrf.token)
            .cookie(RefreshCookieManager.CSRF_COOKIE_NAME, csrf.cookie)
            .bodyValue(GmailDisconnectRequest(deleteExtractions = true))
            .exchange()
            .expectStatus().isOk

        client.options()
            .uri("/gmail/disconnect")
            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "DELETE")
            .exchange()
            .expectStatus().isOk
    }

    private fun csrf(): CsrfFixture {
        val cors = corsConfigurationSource.getCorsConfiguration(
            MockServerWebExchange.from(MockServerHttpRequest.get("/auth/csrf").build())
        )
        assertThat(cors?.allowedOrigins).contains(ALLOWED_ORIGIN)
        val result = client.get()
            .uri("/auth/csrf")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        val cookie = requireNotNull(
            result.responseCookies[RefreshCookieManager.CSRF_COOKIE_NAME]?.firstOrNull()
        )
        val token = Regex("\"token\":\"([^\"]+)\"")
            .find(body(result))
            ?.groupValues
            ?.get(1)
            ?: error("CSRF token missing from response")
        return CsrfFixture(cookie.value, token)
    }

    private fun expiredAccessToken(): String =
        Jwts.builder()
            .subject(userId.toString())
            .id("expired-access-jti")
            .issuer("https://api.example.test")
            .audience().add("duit-web-test").and()
            .claim(JwtService.TOKEN_TYPE_CLAIM, "access")
            .issuedAt(Date.from(Instant.now().minusSeconds(7_200)))
            .expiration(Date.from(Instant.now().minusSeconds(3_600)))
            .signWith(
                Keys.hmacShaKeyFor(
                    "test-secret-key-that-is-long-enough-for-hmac-sha-signing".toByteArray()
                )
            )
            .compact()

    private fun assertCorrelated(result: EntityExchangeResult<ByteArray>, code: String) {
        val requestId = requireNotNull(
            result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME)
        )
        assertThat(body(result)).contains("\"code\":\"$code\"").contains(requestId)
        assertThat(result.status).isEqualTo(HttpStatus.FORBIDDEN)
    }

    private fun body(result: EntityExchangeResult<ByteArray>): String =
        String(requireNotNull(result.responseBody), StandardCharsets.UTF_8)

    private fun session(refreshToken: String): RefreshSessionResult {
        val now = Instant.now()
        val user = User(
            id = userId,
            email = "user@example.test",
            passwordHash = "not-returned",
            fullName = "Example User",
            createdAt = now,
            updatedAt = now
        )
        return RefreshSessionResult(
            auth = AuthResponse(
                token = "access-token",
                user = user.toAuthResponse(),
                expiresAt = now.plusSeconds(900)
            ),
            refreshToken = refreshToken,
            refreshExpiresAt = now.plusSeconds(3600)
        )
    }

    private data class CsrfFixture(val cookie: String, val token: String)

    companion object {
        private const val ALLOWED_ORIGIN = "http://localhost:3000"
        private const val PRIVACY_ACCESS_TOKEN = "privacy-valid-token"
    }
}
