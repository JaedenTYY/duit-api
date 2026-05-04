package com.duit.auth

import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import javax.crypto.SecretKey

@Service
class JwtService(
    @Value("\${jwt.secret}") private val secret: String,
    @Value("\${jwt.expiry-seconds}") private val expirySeconds: Long,
    private val redisTemplate: ReactiveStringRedisTemplate
) {
    private val key: SecretKey by lazy {
        Keys.hmacShaKeyFor(secret.toByteArray(Charsets.UTF_8))
    }

    fun generateToken(userId: UUID): String {
        val now = Instant.now()
        return Jwts.builder()
            .subject(userId.toString())
            .id(UUID.randomUUID().toString())
            .issuedAt(Date.from(now))
            .expiration(Date.from(now.plusSeconds(expirySeconds)))
            .signWith(key)
            .compact()
    }

    fun validateAndExtractUserId(token: String): UUID {
        val claims = Jwts.parser()
            .verifyWith(key)
            .build()
            .parseSignedClaims(token)
            .payload
        return UUID.fromString(claims.subject)
    }

    fun extractJti(token: String): String =
        Jwts.parser().verifyWith(key).build()
            .parseSignedClaims(token).payload.id

    fun extractExpiry(token: String): Instant =
        Jwts.parser().verifyWith(key).build()
            .parseSignedClaims(token).payload.expiration.toInstant()

    suspend fun blockToken(jti: String, ttlSeconds: Long) {
        redisTemplate.opsForValue()
            .set("blocklist:$jti", "1", Duration.ofSeconds(ttlSeconds))
            .awaitSingleOrNull()
    }

    suspend fun isTokenBlocked(jti: String): Boolean =
        redisTemplate.hasKey("blocklist:$jti").awaitSingleOrNull() ?: false
}
