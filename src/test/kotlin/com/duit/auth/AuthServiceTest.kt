package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import java.time.Clock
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
    private val service = AuthService(userRepository, jwtService, clock)
    private val testPassword = listOf("correct", "horse").joinToString("-")

    @Test
    fun `registration returns the exact expiry produced by JWT issuance`() = runBlocking {
        val savedUser = user()
        val issued = issuedToken()
        coEvery { userRepository.existsByEmail("Person@Example.Test") } returns false
        coEvery { userRepository.save(any()) } returns savedUser
        every { jwtService.issueAccessToken(userId) } returns issued

        val response = service.register(
            RegisterRequest(
                email = "Person@Example.Test",
                password = testPassword,
                fullName = "Test Person"
            )
        )

        assertEquals(issued.token, response.token)
        assertEquals(issued.expiresAt, response.expiresAt)
        coVerify(exactly = 1) { userRepository.save(any()) }
    }

    @Test
    fun `login returns the exact same issuance expiry contract as registration`() = runBlocking {
        val savedUser = user(passwordHash = BCryptPasswordEncoder().encode(testPassword))
        val issued = issuedToken()
        coEvery { userRepository.findByEmail("person@example.test") } returns savedUser
        every { jwtService.issueAccessToken(userId) } returns issued

        val response = service.login(
            LoginRequest(
                email = "Person@Example.Test",
                password = testPassword
            )
        )

        assertEquals(issued.token, response.token)
        assertEquals(issued.expiresAt, response.expiresAt)
    }

    @Test
    fun `logout blocklist TTL uses the injected clock`() = runBlocking {
        val validated = validatedToken(expiresAt = now.plusSeconds(600))
        coEvery { jwtService.blockToken(any(), any()) } returns Unit

        service.logout(validated)

        coVerify(exactly = 1) { jwtService.blockToken(validated.jti, 600) }
    }

    @Test
    fun `logout does not write non-positive TTL to Redis`() = runBlocking {
        service.logout(validatedToken(expiresAt = now))
        service.logout(validatedToken(expiresAt = now.minusSeconds(1)))

        coVerify(exactly = 0) { jwtService.blockToken(any(), any()) }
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

    private fun validatedToken(expiresAt: Instant) = ValidatedAccessToken(
        userId = userId,
        jti = "validated-jti",
        issuedAt = now.minusSeconds(60),
        expiresAt = expiresAt
    )
}
