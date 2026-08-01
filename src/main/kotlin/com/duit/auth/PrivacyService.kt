package com.duit.auth

import com.duit.ratelimit.RateLimitCoordinator
import com.duit.user.UserRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactive.awaitFirstOrNull
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.util.UUID

@Service
class PrivacyService(
    private val userRepository: UserRepository,
    private val databaseClient: DatabaseClient,
    private val refreshSessionStore: RefreshSessionStore,
    private val refreshSessionProperties: RefreshSessionProperties,
    private val redisTemplate: ReactiveStringRedisTemplate,
    private val rateLimitStore: com.duit.ratelimit.RateLimitStore,
    private val tokenCodec: RefreshTokenCodec,
    private val clock: Clock,
    private val jwtProperties: JwtProperties,
    private val transactionalOperator: TransactionalOperator
) {
    private val passwordEncoder = BCryptPasswordEncoder(12)

    suspend fun verifyPassword(userId: UUID, password: String): Boolean {
        val user = userRepository.findById(userId) ?: return false
        return passwordEncoder.matches(password, user.passwordHash)
    }

    suspend fun deleteAccount(userId: UUID, request: DeleteAccountRequest): Boolean {
        require(request.confirmationPhrase == "DELETE MY ACCOUNT") { "Invalid confirmation phrase" }
        require(verifyPassword(userId, request.currentPassword)) { "Invalid password" }

        val operationId = UUID.randomUUID().toString()
        val markerKey = tokenCodec.deletedMarkerKey(userId)
        val leaseKey = "duit:privacy:lease:${tokenCodec.deletedMarkerKey(userId)}"

        val markerTtl = getMarkerTtl(Duration.ofSeconds(jwtProperties.expirySeconds))

        // 1. Acquire distributed privacy lease
        val decision = rateLimitStore.acquireLease(leaseKey, 1, Duration.ofMinutes(2), operationId).awaitSingle()
        if (!decision.acquired) {
            throw IllegalStateException("A privacy operation is already in progress.")
        }

        try {
            // 2. Create deletion marker
            val marked = redisTemplate.opsForValue().setIfAbsent(markerKey, operationId, markerTtl).awaitSingleOrNull() ?: false
            if (!marked) {
                val existing = redisTemplate.opsForValue().get(markerKey).awaitSingleOrNull()
                if (existing != operationId) throw IllegalStateException("A deletion is already in progress.")
            }

            // 3. Execute DB Deletion in Transaction
            try {
                transactionalOperator.execute { executeDeletionGraph(userId) }.then().awaitFirstOrNull()
            } catch (ex: Exception) {
                // If failed, rollback marker if it matches operationId
                val script = org.springframework.data.redis.core.script.DefaultRedisScript(
                    "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
                    Long::class.javaObjectType
                )
                redisTemplate.execute(script, listOf(markerKey), listOf(operationId)).awaitFirstOrNull()
                throw ex
            }

            // 4. Invalidate families atomically
            refreshSessionStore.revokeAccount(userId, operationId).awaitSingleOrNull()
            
            return true
        } finally {
            rateLimitStore.releaseLease(leaseKey, operationId).awaitSingleOrNull()
        }
    }

    private fun executeDeletionGraph(userId: UUID): Mono<Void> {
        return databaseClient.sql("DELETE FROM receipt_extractions WHERE user_id = :userId")
            .bind("userId", userId).fetch().rowsUpdated()
            .then(databaseClient.sql("DELETE FROM insights WHERE user_id = :userId")
                .bind("userId", userId).fetch().rowsUpdated())
            .then(databaseClient.sql("DELETE FROM anomaly_alerts WHERE user_id = :userId")
                .bind("userId", userId).fetch().rowsUpdated())
            .then(databaseClient.sql("DELETE FROM transactions WHERE user_id = :userId")
                .bind("userId", userId).fetch().rowsUpdated())
            .then(databaseClient.sql("DELETE FROM users WHERE id = :userId")
                .bind("userId", userId).fetch().rowsUpdated())
            .then()
    }

    private fun getMarkerTtl(accessTokenLifetime: Duration, clockSkew: Duration = Duration.ofMinutes(1)): Duration {
        val calculated = accessTokenLifetime.plus(clockSkew)
        return if (calculated > refreshSessionProperties.absoluteTimeout) calculated else refreshSessionProperties.absoluteTimeout
    }
}
