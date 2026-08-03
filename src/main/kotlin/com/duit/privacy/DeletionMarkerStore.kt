package com.duit.privacy

import com.duit.auth.JwtProperties
import com.duit.auth.RefreshSessionProperties
import com.duit.auth.RefreshTokenCodec
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.UUID

@Component
class DeletionMarkerStore(
    private val redisTemplate: ReactiveStringRedisTemplate,
    private val tokenCodec: RefreshTokenCodec,
    private val refreshProperties: RefreshSessionProperties,
    jwtProperties: JwtProperties
) {
    private val markerTtl = maxOf(
        refreshProperties.absoluteTimeout,
        Duration.ofSeconds(jwtProperties.expirySeconds + jwtProperties.allowedClockSkewSeconds)
    )

    fun key(userId: UUID): String = tokenCodec.deletedUserMarkerKey(userId)

    fun isMarked(userId: UUID): Mono<Boolean> =
        redisTemplate.hasKey(key(userId))
            .timeout(refreshProperties.redisTimeout)
            .onErrorMap(::unavailable)

    fun create(userId: UUID, operationId: UUID): Mono<Boolean> =
        redisTemplate.opsForValue()
            .setIfAbsent(key(userId), operationId.toString(), markerTtl)
            .timeout(refreshProperties.redisTimeout)
            .onErrorMap(::unavailable)

    fun removeIfOwned(userId: UUID, operationId: UUID): Mono<Boolean> =
        redisTemplate.execute(
            REMOVE_IF_OWNED_SCRIPT,
            listOf(key(userId)),
            listOf(operationId.toString())
        )
            .single()
            .timeout(refreshProperties.redisTimeout)
            .map { it == 1L }
            .onErrorMap(::unavailable)

    private fun unavailable(error: Throwable): Throwable =
        if (error is PrivacyInfrastructureUnavailableException) error
        else PrivacyInfrastructureUnavailableException(error)

    companion object {
        private val REMOVE_IF_OWNED_SCRIPT = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """.trimIndent(),
            Long::class.java
        )
    }
}
