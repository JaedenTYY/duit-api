package com.duit.auth

import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeoutException

interface RefreshSessionStore {
    fun create(
        userId: UUID,
        token: RefreshTokenMaterial,
        issuedAt: Instant,
        idleExpiresAt: Instant,
        absoluteExpiresAt: Instant
    ): Mono<Boolean>

    fun rotate(
        presented: RefreshTokenMaterial,
        requestId: UUID,
        successor: RefreshTokenMaterial,
        encryptedSuccessor: String,
        now: Instant,
        idleExpiresAt: Instant
    ): Mono<RefreshRotationResult>

    fun revoke(
        presented: RefreshTokenMaterial,
        reason: String
    ): Mono<Boolean>

    fun revokeAccount(
        userId: UUID,
        operationId: String
    ): Mono<Int>
}

@Component
class RedisRefreshSessionStore(
    private val redisTemplate: ReactiveStringRedisTemplate,
    private val properties: RefreshSessionProperties,
    private val tokenCodec: RefreshTokenCodec
) : RefreshSessionStore {
    override fun create(
        userId: UUID,
        token: RefreshTokenMaterial,
        issuedAt: Instant,
        idleExpiresAt: Instant,
        absoluteExpiresAt: Instant
    ): Mono<Boolean> =
        execute(
            CREATE_SCRIPT,
            listOf(
                token.familyKey,
                tokenCodec.consumedKey(token),
                tokenCodec.deletedMarkerKey(userId),
                tokenCodec.userIndexKey(userId)
            ),
            listOf(
                userId.toString(),
                token.tokenDigest,
                issuedAt.toEpochMilli().toString(),
                idleExpiresAt.toEpochMilli().toString(),
                absoluteExpiresAt.toEpochMilli().toString(),
                properties.maxActiveFamilies.toString()
            )
        ).map {
            when (it) {
                "CREATED" -> true
                "MAX_FAMILIES_EXCEEDED" -> throw MaxFamiliesExceededException()
                "DELETED" -> throw AccountDeletedException()
                else -> false
            }
        }

    override fun rotate(
        presented: RefreshTokenMaterial,
        requestId: UUID,
        successor: RefreshTokenMaterial,
        encryptedSuccessor: String,
        now: Instant,
        idleExpiresAt: Instant
    ): Mono<RefreshRotationResult> {
        require(presented.familyKey == successor.familyKey) {
            "Refresh successor must remain in the same session family"
        }
        val retryKey = tokenCodec.retryKey(presented, requestId)
        return execute(
            ROTATE_SCRIPT,
            listOf(presented.familyKey, tokenCodec.consumedKey(presented), retryKey),
            listOf(
                presented.tokenDigest,
                requestId.toString().lowercase(),
                successor.tokenDigest,
                encryptedSuccessor,
                now.toEpochMilli().toString(),
                idleExpiresAt.toEpochMilli().toString(),
                properties.duplicateRetryWindow.toMillis().toString()
            )
        ).map(::parseRotation)
    }

    override fun revoke(
        presented: RefreshTokenMaterial,
        reason: String
    ): Mono<Boolean> =
        execute(
            REVOKE_SCRIPT,
            listOf(presented.familyKey, tokenCodec.consumedKey(presented)),
            listOf(presented.tokenDigest, reason)
        ).map { it == "REVOKED" || it == "ALREADY_REVOKED" }

    override fun revokeAccount(userId: UUID, operationId: String): Mono<Int> =
        redisTemplate.execute(
            REVOKE_ACCOUNT_SCRIPT,
            listOf(tokenCodec.deletedMarkerKey(userId), tokenCodec.userIndexKey(userId)),
            listOf(operationId)
        )
            .single()
            .timeout(properties.redisTimeout)
            .map { it.toInt() }

    private fun execute(
        script: DefaultRedisScript<String>,
        keys: List<String>,
        args: List<String>
    ): Mono<String> =
        redisTemplate.execute(script, keys, args)
            .single()
            .timeout(properties.redisTimeout)
            .onErrorMap { error ->
                if (error is RefreshSessionUnavailableException) error
                else RefreshSessionUnavailableException(
                    if (error is TimeoutException) error else error
                )
            }

    private fun parseRotation(raw: String): RefreshRotationResult {
        val fields = raw.split('|', limit = 6)
        val outcome = RefreshRotationOutcome.valueOf(fields[0])
        if (fields.size == 1) {
            return RefreshRotationResult(outcome, null, null, null, null)
        }
        return RefreshRotationResult(
            outcome = outcome,
            userId = fields.getOrNull(1)?.takeIf(String::isNotBlank)?.let(UUID::fromString),
            encryptedSuccessor = fields.getOrNull(2)?.takeIf(String::isNotBlank),
            idleExpiresAt = fields.getOrNull(3)?.takeIf(String::isNotBlank)
                ?.toLong()?.let(Instant::ofEpochMilli),
            absoluteExpiresAt = fields.getOrNull(4)?.takeIf(String::isNotBlank)
                ?.toLong()?.let(Instant::ofEpochMilli)
        )
    }

    companion object {
        private val CREATE_SCRIPT = DefaultRedisScript(
            """
            if redis.call('EXISTS', KEYS[3]) == 1 then
              return 'DELETED'
            end
            local members = redis.call('ZRANGE', KEYS[4], 0, -1)
            for _, member in ipairs(members) do
              if redis.call('EXISTS', member) == 0 then
                redis.call('ZREM', KEYS[4], member)
              else
                local exp = redis.call('HGET', member, 'absolute_expires_at_ms')
                if exp and tonumber(ARGV[3]) >= tonumber(exp) then
                  redis.call('ZREM', KEYS[4], member)
                end
              end
            end
            if redis.call('ZCARD', KEYS[4]) >= tonumber(ARGV[6]) then
              return 'MAX_FAMILIES_EXCEEDED'
            end
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 'COLLISION'
            end
            redis.call('HSET', KEYS[1],
              'user_id', ARGV[1],
              'current_digest', ARGV[2],
              'issued_at_ms', ARGV[3],
              'last_used_ms', ARGV[3],
              'idle_expires_at_ms', ARGV[4],
              'absolute_expires_at_ms', ARGV[5],
              'rotation', '0',
              'revoked', '0')
            redis.call('PEXPIREAT', KEYS[1], ARGV[5])
            redis.call('PEXPIREAT', KEYS[2], ARGV[5])
            redis.call('ZADD', KEYS[4], ARGV[3], KEYS[1])
            redis.call('PEXPIREAT', KEYS[4], tonumber(ARGV[5]) - tonumber(ARGV[3]) + tonumber(ARGV[5]))
            -- We extend the user index absolute expiry further to ensure it survives longer than any token.
            -- Actually, just using absolute expiry is safe if updated on rotation, but here we just PEXPIREAT it.
            return 'CREATED'
            """.trimIndent(),
            String::class.java
        )

        private val ROTATE_SCRIPT = DefaultRedisScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 'INVALID'
            end
            if redis.call('HGET', KEYS[1], 'revoked') == '1' then
              return 'REVOKED'
            end

            local now = tonumber(ARGV[5])
            local idle = tonumber(redis.call('HGET', KEYS[1], 'idle_expires_at_ms'))
            local absolute = tonumber(redis.call('HGET', KEYS[1], 'absolute_expires_at_ms'))
            if now >= absolute or now >= idle then
              redis.call('HSET', KEYS[1], 'revoked', '1', 'revoked_reason', 'expired')
              return 'EXPIRED'
            end

            local current = redis.call('HGET', KEYS[1], 'current_digest')
            if current == ARGV[1] then
              local next_idle = math.min(tonumber(ARGV[6]), absolute)
              redis.call('SADD', KEYS[2], current)
              redis.call('HSET', KEYS[1],
                'previous_digest', current,
                'previous_request_id', ARGV[2],
                'current_digest', ARGV[3],
                'last_used_ms', ARGV[5],
                'idle_expires_at_ms', tostring(next_idle),
                'rotation', tostring(tonumber(redis.call('HGET', KEYS[1], 'rotation')) + 1))
              redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[7])
              redis.call('PEXPIREAT', KEYS[1], absolute)
              redis.call('PEXPIREAT', KEYS[2], absolute)
              local user = redis.call('HGET', KEYS[1], 'user_id')
              return table.concat({'ROTATED', user, ARGV[4], tostring(next_idle), tostring(absolute)}, '|')
            end

            if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
              local previous = redis.call('HGET', KEYS[1], 'previous_digest')
              local previous_request = redis.call('HGET', KEYS[1], 'previous_request_id')
              local cached = redis.call('GET', KEYS[3])
              if previous == ARGV[1] and previous_request == ARGV[2] and cached then
                local user = redis.call('HGET', KEYS[1], 'user_id')
                local current_idle = redis.call('HGET', KEYS[1], 'idle_expires_at_ms')
                return table.concat({'DUPLICATE', user, cached, current_idle, tostring(absolute)}, '|')
              end
              redis.call('HSET', KEYS[1], 'revoked', '1', 'revoked_reason', 'replay')
              return 'REPLAY'
            end
            return 'INVALID'
            """.trimIndent(),
            String::class.java
        )

        private val REVOKE_SCRIPT = DefaultRedisScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 'UNKNOWN'
            end
            if redis.call('HGET', KEYS[1], 'revoked') == '1' then
              return 'ALREADY_REVOKED'
            end
            local current = redis.call('HGET', KEYS[1], 'current_digest')
            if current == ARGV[1] or redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
              redis.call('HSET', KEYS[1], 'revoked', '1', 'revoked_reason', ARGV[2])
              return 'REVOKED'
            end
            return 'UNKNOWN'
            """.trimIndent(),
            String::class.java
        )

        private val REVOKE_ACCOUNT_SCRIPT = DefaultRedisScript(
            """
            local marker = redis.call('GET', KEYS[1])
            if marker ~= ARGV[1] then
              return '0'
            end
            local members = redis.call('ZRANGE', KEYS[2], 0, -1)
            local count = 0
            for _, member in ipairs(members) do
              redis.call('DEL', member)
              redis.call('DEL', member .. ':consumed')
              count = count + 1
            end
            redis.call('DEL', KEYS[2])
            return tostring(count)
            """.trimIndent(),
            String::class.java
        )
    }
}
