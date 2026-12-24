package com.duit.auth

import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.UnsupportedJwtException
import io.jsonwebtoken.security.Keys
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID

class JwtServiceTest {
    private val fixedInstant = Instant.parse("2026-07-27T04:05:06Z")
    private val userId = UUID.fromString("dca1e09e-6e45-4c95-a1fd-5bcaa2430f70")
    private val signingSecret = "test-signing-material-".padEnd(48, 'x')
    private val otherSigningSecret = "different-test-material-".padEnd(48, 'y')

    @Test
    fun `issuance uses one fixed clock value and configured non-default expiry`() {
        val service = service(expirySeconds = 1_237)

        val issued = service.issueAccessToken(userId)
        val validated = service.validateAccessToken(issued.token)

        assertEquals(fixedInstant, validated.issuedAt)
        assertEquals(fixedInstant.plusSeconds(1_237), validated.expiresAt)
        assertEquals(validated.expiresAt, validated.acceptedUntil)
        assertEquals(validated.expiresAt, issued.expiresAt)
        assertEquals(userId, validated.userId)
        assertEquals(issued.jti, validated.jti)
        assertTrue(issued.jti.isNotBlank())
    }

    @Test
    fun `access token requires configured issuer audience and token type`() {
        assertThrows(JwtException::class.java) {
            service().validateAccessToken(
                signedToken(userId.toString(), "wrong-issuer", issuer = "https://other.example")
            )
        }
        assertThrows(JwtException::class.java) {
            service().validateAccessToken(
                signedToken(userId.toString(), "wrong-audience", audience = "other-client")
            )
        }
        assertThrows(JwtException::class.java) {
            service().validateAccessToken(
                signedToken(userId.toString(), "wrong-type", tokenType = "refresh")
            )
        }
        assertThrows(JwtException::class.java) {
            service().validateAccessToken(
                signedToken(userId.toString(), "missing-type", tokenType = null)
            )
        }
    }

    // CVE-2026-142242: jjwt inflates a compressed encrypted token without a limit, but only after decrypting it.
    @Test
    fun `an encrypted token is refused before it is decrypted or inflated`() {
        val publicKey = Jwts.SIG.RS256.keyPair().build().public
        val token = Jwts.builder()
            .content(ByteArray(20_000_000))
            .encryptWith(publicKey, Jwts.KEY.RSA_OAEP_256, Jwts.ENC.A256GCM)
            .compressWith(Jwts.ZIP.DEF)
            .compact()

        val error = assertThrows(UnsupportedJwtException::class.java) {
            service().validateAccessToken(token)
        }
        assertTrue(error.message.orEmpty().contains("decrypt", ignoreCase = true), error.message)
    }

    @Test
    fun `invalid UUID subject is rejected`() {
        val token = signedToken(subject = "not-a-uuid", jti = "valid-jti")

        assertThrows(JwtException::class.java) {
            service().validateAccessToken(token)
        }
    }

    @Test
    fun `missing JWT ID is rejected`() {
        val token = signedToken(subject = userId.toString(), jti = null)

        assertThrows(JwtException::class.java) {
            service().validateAccessToken(token)
        }
    }

    @Test
    fun `missing issued-at claim is rejected`() {
        val token = Jwts.builder()
            .subject(userId.toString())
            .id("missing-issued-at")
            .issuer(TEST_ISSUER)
            .audience().add(TEST_AUDIENCE).and()
            .claim(JwtService.TOKEN_TYPE_CLAIM, "access")
            .expiration(Date.from(fixedInstant.plusSeconds(600)))
            .signWith(Keys.hmacShaKeyFor(signingSecret.toByteArray()))
            .compact()

        assertThrows(JwtException::class.java) {
            service().validateAccessToken(token)
        }
    }

    @Test
    fun `missing expiration claim is rejected`() {
        val token = Jwts.builder()
            .subject(userId.toString())
            .id("missing-expiration")
            .issuer(TEST_ISSUER)
            .audience().add(TEST_AUDIENCE).and()
            .claim(JwtService.TOKEN_TYPE_CLAIM, "access")
            .issuedAt(Date.from(fixedInstant))
            .signWith(Keys.hmacShaKeyFor(signingSecret.toByteArray()))
            .compact()

        assertThrows(JwtException::class.java) {
            service().validateAccessToken(token)
        }
    }

    @Test
    fun `expired token outside configured skew is rejected`() {
        val token = signedToken(
            subject = userId.toString(),
            jti = "expired-token",
            expiration = fixedInstant.minusSeconds(31)
        )

        assertThrows(ExpiredJwtException::class.java) {
            service(allowedClockSkewSeconds = 30).validateAccessToken(token)
        }
    }

    @Test
    fun `invalid signature is rejected`() {
        val otherKey = Keys.hmacShaKeyFor(otherSigningSecret.toByteArray())
        val token = Jwts.builder()
            .subject(userId.toString())
            .id("different-signature")
            .issuer(TEST_ISSUER)
            .audience().add(TEST_AUDIENCE).and()
            .claim(JwtService.TOKEN_TYPE_CLAIM, "access")
            .issuedAt(Date.from(fixedInstant))
            .expiration(Date.from(fixedInstant.plusSeconds(600)))
            .signWith(otherKey)
            .compact()

        assertThrows(JwtException::class.java) {
            service().validateAccessToken(token)
        }
    }

    @Test
    fun `configured clock skew accepts only its explicit tolerance`() {
        val withinSkew = signedToken(
            subject = userId.toString(),
            jti = "within-skew",
            expiration = fixedInstant.minusSeconds(20)
        )

        val validated = service(allowedClockSkewSeconds = 30).validateAccessToken(withinSkew)

        assertEquals("within-skew", validated.jti)
        assertTrue(validated.expiresAt.isBefore(fixedInstant))
        assertEquals(validated.expiresAt.plusSeconds(30), validated.acceptedUntil)
    }

    @Test
    fun `invalid JWT configuration is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            properties(expirySeconds = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            properties(secret = "too-short")
        }
        assertThrows(IllegalArgumentException::class.java) {
            properties(allowedClockSkewSeconds = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            properties(allowedClockSkewSeconds = 301)
        }
    }

    private fun service(
        expirySeconds: Long = 600,
        allowedClockSkewSeconds: Long = 0
    ) = JwtService(
        properties = properties(
            expirySeconds = expirySeconds,
            allowedClockSkewSeconds = allowedClockSkewSeconds
        ),
        clock = Clock.fixed(fixedInstant, ZoneOffset.UTC),
        redisTemplate = mockk<ReactiveStringRedisTemplate>(relaxed = true)
    )

    private fun signedToken(
        subject: String,
        jti: String?,
        expiration: Instant = fixedInstant.plusSeconds(600),
        issuer: String = TEST_ISSUER,
        audience: String = TEST_AUDIENCE,
        tokenType: String? = "access"
    ): String {
        val builder = Jwts.builder()
            .subject(subject)
            .issuer(issuer)
            .audience().add(audience).and()
            .issuedAt(Date.from(fixedInstant))
            .expiration(Date.from(expiration))
        if (tokenType != null) builder.claim(JwtService.TOKEN_TYPE_CLAIM, tokenType)
        if (jti != null) builder.id(jti)
        return builder
            .signWith(Keys.hmacShaKeyFor(signingSecret.toByteArray()))
            .compact()
    }

    private fun properties(
        secret: String = signingSecret,
        expirySeconds: Long = 60,
        allowedClockSkewSeconds: Long = 0
    ) = JwtProperties(
        secret = secret,
        expirySeconds = expirySeconds,
        issuer = TEST_ISSUER,
        audience = TEST_AUDIENCE,
        accessTokenType = "access",
        allowedClockSkewSeconds = allowedClockSkewSeconds
    )

    private companion object {
        const val TEST_ISSUER = "https://api.example.test"
        const val TEST_AUDIENCE = "duit-web-test"
    }
}
