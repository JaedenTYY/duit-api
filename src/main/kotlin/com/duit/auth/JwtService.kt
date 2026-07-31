package com.duit.auth

import io.jsonwebtoken.Jwts
import io.jsonwebtoken.MalformedJwtException
import io.jsonwebtoken.security.Keys
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID
import javax.crypto.SecretKey

@Service
class JwtService(
    private val properties: JwtProperties,
    private val clock: Clock,
    private val redisTemplate: ReactiveStringRedisTemplate
) {
    private val key: SecretKey by lazy {
        Keys.hmacShaKeyFor(properties.secret.toByteArray(Charsets.UTF_8))
    }

    private val parser by lazy {
        Jwts.parser()
            .verifyWith(key)
            .requireIssuer(properties.issuer)
            .requireAudience(properties.audience)
            .clock { Date.from(clock.instant()) }
            .clockSkewSeconds(properties.allowedClockSkewSeconds)
            .build()
    }

    fun issueAccessToken(userId: UUID): IssuedAccessToken {
        val issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val expiresAt = issuedAt.plusSeconds(properties.expirySeconds)
        val jti = UUID.randomUUID().toString()
        val token = Jwts.builder()
            .subject(userId.toString())
            .id(jti)
            .issuer(properties.issuer)
            .audience().add(properties.audience).and()
            .claim(TOKEN_TYPE_CLAIM, properties.accessTokenType)
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(expiresAt))
            .signWith(key)
            .compact()

        return IssuedAccessToken(
            token = token,
            expiresAt = expiresAt,
            jti = jti
        )
    }

    fun validateAccessToken(token: String): ValidatedAccessToken {
        val claims = parser
            .parseSignedClaims(token)
            .payload

        val subject = claims.subject?.takeIf(String::isNotBlank)
            ?: throw MalformedJwtException("Missing subject claim")
        val userId = try {
            UUID.fromString(subject)
        } catch (_: IllegalArgumentException) {
            throw MalformedJwtException("Invalid subject claim")
        }
        val jti = claims.id?.takeIf(String::isNotBlank)
            ?: throw MalformedJwtException("Missing JWT ID claim")
        val issuedAt = claims.issuedAt?.toInstant()
            ?: throw MalformedJwtException("Missing issued-at claim")
        val expiresAt = claims.expiration?.toInstant()
            ?: throw MalformedJwtException("Missing expiration claim")
        val tokenType = claims[TOKEN_TYPE_CLAIM] as? String
        if (tokenType != properties.accessTokenType) {
            throw MalformedJwtException("Invalid token type")
        }
        val latestAllowedIssuedAt = clock.instant().plusSeconds(properties.allowedClockSkewSeconds)
        if (issuedAt.isAfter(latestAllowedIssuedAt)) {
            throw MalformedJwtException("Issued-at claim is in the future")
        }

        return ValidatedAccessToken(
            userId = userId,
            jti = jti,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            acceptedUntil = acceptanceHorizon(expiresAt)
        )
    }

    private fun acceptanceHorizon(expiresAt: Instant): Instant =
        expiresAt.plusSeconds(properties.allowedClockSkewSeconds)

    suspend fun blockToken(jti: String, ttlSeconds: Long) {
        if (ttlSeconds <= 0) return
        redisTemplate.opsForValue()
            .set("blocklist:$jti", "1", Duration.ofSeconds(ttlSeconds))
            .awaitSingleOrNull()
    }

    suspend fun isTokenBlocked(jti: String): Boolean =
        redisTemplate.hasKey("blocklist:$jti").awaitSingleOrNull() ?: false

    companion object {
        const val TOKEN_TYPE_CLAIM = "token_type"
    }
}

data class IssuedAccessToken(
    val token: String,
    val expiresAt: Instant,
    val jti: String
)

data class ValidatedAccessToken(
    val userId: UUID,
    val jti: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val acceptedUntil: Instant
)
