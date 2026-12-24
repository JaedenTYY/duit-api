package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import com.duit.privacy.LegalDocumentService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AuthServiceTest {
    private val now = Instant.parse("2026-07-27T05:00:00Z")
    private val expiresAt = now.plusSeconds(7_200)
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val userId = UUID.fromString("d92f2ea0-6a2c-43ea-a867-1a513be29aae")
    private val userRepository = mockk<UserRepository>()
    private val jwtService = mockk<JwtService>()
    private val refreshSessionService = mockk<RefreshSessionService>(relaxed = true)
    private val passwordEncoder = BCryptPasswordEncoder(4)
    private val legalDocuments = mockk<LegalDocumentService>(relaxed = true)
    private val service = AuthService(
        userRepository,
        jwtService,
        refreshSessionService,
        passwordEncoder,
        legalDocuments,
        clock
    )
    private val testPassword = listOf("correct", "horse").joinToString("-")

    @Test
    fun `registration returns the exact expiry produced by JWT issuance`() = runBlocking {
        val savedUser = user()
        val issued = issuedToken()
        coEvery { userRepository.existsByEmail("person@example.test") } returns false
        coEvery { userRepository.save(any()) } returns savedUser
        coEvery { refreshSessionService.start(savedUser) } returns refreshSession(issued)

        val response = service.register(
            RegisterRequest(
                email = " Person@Example.Test ",
                password = testPassword,
                fullName = "Test Person",
                acceptedTermsVersion = "1.0",
                acknowledgedPrivacyVersion = "1.0"
            )
        )

        assertEquals(issued.token, response.auth.token)
        assertEquals(issued.expiresAt, response.auth.expiresAt)
        coVerify(exactly = 1) {
            userRepository.save(match { it.email == "person@example.test" })
        }
    }

    @Test
    fun `login returns the exact same issuance expiry contract as registration`() = runBlocking {
        val savedUser = user(passwordHash = requireNotNull(passwordEncoder.encode(testPassword)))
        val issued = issuedToken()
        coEvery { userRepository.findByEmail("person@example.test") } returns savedUser
        coEvery { refreshSessionService.start(savedUser) } returns refreshSession(issued)

        val response = service.login(
            LoginRequest(
                email = " Person@Example.Test ",
                password = testPassword
            )
        )

        assertEquals(issued.token, response.auth.token)
        assertEquals(issued.expiresAt, response.auth.expiresAt)
    }

    @Test
    fun `logout well before nominal expiry covers the complete acceptance horizon`() =
        assertLogoutTtl(now, now.plusSeconds(600), now.plusSeconds(630), 630)

    @Test
    fun `logout one second before nominal expiry includes clock skew`() =
        assertLogoutTtl(now, now.plusSeconds(1), now.plusSeconds(31), 31)

    @Test
    fun `logout exactly at nominal expiry still covers the clock skew window`() =
        assertLogoutTtl(now, now, now.plusSeconds(30), 30)

    @Test
    fun `logout after nominal expiry but within clock skew remains blocklisted`() =
        assertLogoutTtl(now, now.minusSeconds(20), now.plusSeconds(10), 10)

    @Test
    fun `logout immediately before the final acceptance horizon rounds upward`() =
        assertLogoutTtl(now, now.minusSeconds(29), now.plusNanos(1), 1)

    @Test
    fun `fractional positive logout lifetime rounds upward to cover validation`() =
        assertLogoutTtl(now, now.plusMillis(200), now.plusMillis(1_200), 2)

    @Test
    fun `Redis TTL covers every instant at which validation may still succeed`() =
        assertLogoutTtl(now, now.minusMillis(29_500), now.plusMillis(500), 1)

    @Test
    fun `logout does not write once the complete acceptance horizon has passed`() = runBlocking {
        val localJwtService = mockk<JwtService>()
        val localService = AuthService(
            userRepository,
            localJwtService,
            refreshSessionService,
            passwordEncoder,
            legalDocuments,
            Clock.fixed(now, ZoneOffset.UTC)
        )

        localService.logout(null, validatedToken(now.minusSeconds(30), now))
        localService.logout(null, validatedToken(now.minusSeconds(31), now.minusSeconds(1)))

        coVerify(exactly = 0) { localJwtService.blockToken(any(), any()) }
    }

    private fun assertLogoutTtl(
        currentTime: Instant,
        nominalExpiry: Instant,
        acceptedUntil: Instant,
        expectedTtl: Long
    ) = runBlocking {
        require(!Duration.between(currentTime, acceptedUntil).isNegative)
        val localJwtService = mockk<JwtService>()
        coEvery { localJwtService.blockToken(any(), any()) } returns Unit
        val localService = AuthService(
            userRepository,
            localJwtService,
            refreshSessionService,
            passwordEncoder,
            legalDocuments,
            Clock.fixed(currentTime, ZoneOffset.UTC)
        )
        val validated = validatedToken(nominalExpiry, acceptedUntil)

        localService.logout(null, validated)

        coVerify(exactly = 1) {
            localJwtService.blockToken(validated.jti, expectedTtl)
        }
    }

    private fun user(passwordHash: String = "unused-hash") = User(
        id = userId,
        email = "person@example.test",
        passwordHash = passwordHash,
        fullName = "Test Person",
        createdAt = now,
        updatedAt = now
    )

    private fun issuedToken() = IssuedAccessToken(
        token = "signed-token",
        expiresAt = expiresAt,
        jti = "issued-jti"
    )

    private fun refreshSession(issued: IssuedAccessToken) = RefreshSessionResult(
        auth = AuthResponse(issued.token, user().toAuthResponse(), issued.expiresAt),
        refreshToken = "refresh-token",
        refreshExpiresAt = now.plus(Duration.ofDays(7))
    )

    private fun validatedToken(expiresAt: Instant, acceptedUntil: Instant) = ValidatedAccessToken(
        userId = userId,
        jti = "validated-jti",
        issuedAt = now.minusSeconds(60),
        expiresAt = expiresAt,
        acceptedUntil = acceptedUntil
    )
}
