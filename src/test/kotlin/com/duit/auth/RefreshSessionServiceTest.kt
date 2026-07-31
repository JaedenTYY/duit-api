package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class RefreshSessionServiceTest {
    private val now = Instant.parse("2026-07-31T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val properties = RefreshSessionProperties(
        keySecret = "refresh-session-unit-test-secret-with-32-bytes",
        retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
        allowedOrigins = listOf("https://app.example.test")
    )
    private val codec = RefreshTokenCodec(properties)
    private val cipher = RefreshRetryCipher(properties)
    private val store = mockk<RefreshSessionStore>()
    private val users = mockk<UserRepository>()
    private val jwt = mockk<JwtService>()
    private val metrics = mockk<SessionSecurityMetrics>(relaxed = true)
    private val service = RefreshSessionService(
        store,
        codec,
        cipher,
        properties,
        users,
        jwt,
        metrics,
        clock
    )

    @Test
    fun `new family stores an opaque token and returns nominal access expiry`() = runBlocking {
        every { store.create(USER_ID, any(), now, any(), any()) } returns Mono.just(true)
        every { jwt.issueAccessToken(USER_ID) } returns issuedAccessToken()

        val result = service.start(user())

        assertThat(codec.material(result.refreshToken)).isNotNull
        assertThat(result.auth.expiresAt).isEqualTo(now.plusSeconds(900))
        assertThat(result.refreshExpiresAt).isEqualTo(now.plus(properties.idleTimeout))
        verify(exactly = 1) {
            store.create(
                USER_ID,
                match { it.rawToken == result.refreshToken },
                now,
                now.plus(properties.idleTimeout),
                now.plus(properties.absoluteTimeout)
            )
        }
    }

    @Test
    fun `rotation returns the one successor accepted by Redis`() = runBlocking {
        val presented = codec.generate()
        every {
            store.rotate(
                presented,
                REQUEST_ID,
                any(),
                any(),
                now,
                now.plus(properties.idleTimeout)
            )
        } answers {
            Mono.just(
                RefreshRotationResult(
                    RefreshRotationOutcome.ROTATED,
                    USER_ID,
                    arg(3),
                    now.plus(properties.idleTimeout),
                    now.plus(properties.absoluteTimeout)
                )
            )
        }
        coEvery { users.findById(USER_ID) } returns user()
        every { jwt.issueAccessToken(USER_ID) } returns issuedAccessToken()

        val result = service.refresh(presented.rawToken, REQUEST_ID)

        assertThat(result.refreshToken).isNotEqualTo(presented.rawToken)
        assertThat(requireNotNull(codec.material(result.refreshToken)).familyKey)
            .isEqualTo(presented.familyKey)
        assertThat(result.refreshExpiresAt).isEqualTo(now.plus(properties.idleTimeout))
    }

    @Test
    fun `duplicate request returns the cached successor without minting another active token`() =
        runBlocking {
            val presented = codec.generate()
            val acceptedSuccessor = codec.successor(presented)
            every { store.rotate(any(), any(), any(), any(), any(), any()) } returns Mono.just(
                RefreshRotationResult(
                    RefreshRotationOutcome.DUPLICATE,
                    USER_ID,
                    cipher.encrypt(acceptedSuccessor.rawToken),
                    now.plus(properties.idleTimeout),
                    now.plus(properties.absoluteTimeout)
                )
            )
            coEvery { users.findById(USER_ID) } returns user()
            every { jwt.issueAccessToken(USER_ID) } returns issuedAccessToken()

            val result = service.refresh(presented.rawToken, REQUEST_ID)

            assertThat(result.refreshToken).isEqualTo(acceptedSuccessor.rawToken)
        }

    @Test
    fun `replay revocation is surfaced through one indistinguishable public exception type`() {
        val presented = codec.generate()
        every { store.rotate(any(), any(), any(), any(), any(), any()) } returns Mono.just(
            RefreshRotationResult(
                RefreshRotationOutcome.REPLAY,
                null,
                null,
                null,
                null
            )
        )

        assertThatThrownBy {
            runBlocking { service.refresh(presented.rawToken, REQUEST_ID) }
        }
            .isInstanceOf(InvalidRefreshSessionException::class.java)
            .extracting("reason")
            .isEqualTo(RefreshFailureReason.REPLAY)
        verify { metrics.familyRevoked("replay") }
    }

    @Test
    fun `Redis outage remains an availability failure rather than an invalid-session response`() {
        val presented = codec.generate()
        every { store.rotate(any(), any(), any(), any(), any(), any()) } returns
            Mono.error(RefreshSessionUnavailableException(IllegalStateException("redis unavailable")))

        assertThatThrownBy {
            runBlocking { service.refresh(presented.rawToken, REQUEST_ID) }
        }.isInstanceOf(RefreshSessionUnavailableException::class.java)
    }

    @Test
    fun `inactive user revokes the newly rotated family`() {
        val presented = codec.generate()
        every { store.rotate(any(), any(), any(), any(), any(), any()) } answers {
            Mono.just(
                RefreshRotationResult(
                    RefreshRotationOutcome.ROTATED,
                    USER_ID,
                    arg(3),
                    now.plus(properties.idleTimeout),
                    now.plus(properties.absoluteTimeout)
                )
            )
        }
        coEvery { users.findById(USER_ID) } returns user(isActive = false)
        every { store.revoke(any(), "user-unavailable") } returns Mono.just(true)

        assertThatThrownBy {
            runBlocking { service.refresh(presented.rawToken, REQUEST_ID) }
        }
            .isInstanceOf(InvalidRefreshSessionException::class.java)
            .extracting("reason")
            .isEqualTo(RefreshFailureReason.INVALID)
        verify(exactly = 1) {
            store.revoke(
                match {
                    it.familyKey == presented.familyKey &&
                        it.tokenDigest != presented.tokenDigest
                },
                "user-unavailable"
            )
        }
    }

    @Test
    fun `inactive user on duplicate retry revokes the cached active successor`() {
        val presented = codec.generate()
        val acceptedSuccessor = codec.successor(presented)
        every { store.rotate(any(), any(), any(), any(), any(), any()) } returns Mono.just(
            RefreshRotationResult(
                RefreshRotationOutcome.DUPLICATE,
                USER_ID,
                cipher.encrypt(acceptedSuccessor.rawToken),
                now.plus(properties.idleTimeout),
                now.plus(properties.absoluteTimeout)
            )
        )
        coEvery { users.findById(USER_ID) } returns user(isActive = false)
        every { store.revoke(any(), "user-unavailable") } returns Mono.just(true)

        assertThatThrownBy {
            runBlocking { service.refresh(presented.rawToken, REQUEST_ID) }
        }.isInstanceOf(InvalidRefreshSessionException::class.java)

        verify(exactly = 1) {
            store.revoke(
                match { it.tokenDigest == acceptedSuccessor.tokenDigest },
                "user-unavailable"
            )
        }
    }

    private fun user(isActive: Boolean = true) = User(
        id = USER_ID,
        email = "person@example.test",
        passwordHash = "unused",
        fullName = "Test Person",
        isActive = isActive,
        createdAt = now,
        updatedAt = now
    )

    private fun issuedAccessToken() = IssuedAccessToken(
        token = "signed-access-token",
        expiresAt = now.plusSeconds(900),
        jti = "access-jti"
    )

    companion object {
        private val USER_ID = UUID.fromString("f5c040d8-4112-43fc-a137-d56218b7d911")
        private val REQUEST_ID = UUID.fromString("018f86a7-4b3c-7d2a-8b20-4fb94f77c921")
    }
}
