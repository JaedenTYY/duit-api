package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Service
class RefreshSessionService(
    private val store: RefreshSessionStore,
    private val tokenCodec: RefreshTokenCodec,
    private val retryCipher: RefreshRetryCipher,
    private val properties: RefreshSessionProperties,
    private val userRepository: UserRepository,
    private val jwtService: JwtService,
    private val metrics: SessionSecurityMetrics,
    private val clock: Clock
) {
    suspend fun start(user: User): RefreshSessionResult {
        val userId = requireNotNull(user.id) { "User ID must be available before session creation" }
        val now = clock.instant()
        val idleExpiresAt = now.plus(properties.idleTimeout)
        val absoluteExpiresAt = now.plus(properties.absoluteTimeout)
        repeat(MAXIMUM_CREATE_ATTEMPTS) {
            val token = tokenCodec.generate()
            if (store.create(userId, token, now, idleExpiresAt, absoluteExpiresAt).awaitSingle()) {
                return sessionResult(user, token.rawToken, idleExpiresAt)
            }
        }
        throw RefreshSessionUnavailableException(
            IllegalStateException("Refresh-session family selector collision")
        )
    }

    suspend fun refresh(rawToken: String?, requestId: UUID): RefreshSessionResult {
        val startedAt = clock.instant()
        val presented = tokenCodec.material(rawToken)
            ?: fail(RefreshFailureReason.INVALID)
        val successor = tokenCodec.successor(presented)
        val encryptedSuccessor = retryCipher.encrypt(successor.rawToken)
        val now = clock.instant()
        val result = try {
            store.rotate(
                presented = presented,
                requestId = requestId,
                successor = successor,
                encryptedSuccessor = encryptedSuccessor,
                now = now,
                idleExpiresAt = now.plus(properties.idleTimeout)
            ).awaitSingle()
        } catch (error: RefreshSessionUnavailableException) {
            metrics.refresh("unavailable")
            throw error
        } finally {
            metrics.recordRefreshLatency(Duration.between(startedAt, clock.instant()))
        }

        when (result.outcome) {
            RefreshRotationOutcome.INVALID -> fail(RefreshFailureReason.INVALID)
            RefreshRotationOutcome.EXPIRED -> fail(RefreshFailureReason.EXPIRED)
            RefreshRotationOutcome.REVOKED -> fail(RefreshFailureReason.REVOKED)
            RefreshRotationOutcome.REPLAY -> {
                metrics.refresh("replay")
                metrics.familyRevoked("replay")
                throw InvalidRefreshSessionException(RefreshFailureReason.REPLAY)
            }
            RefreshRotationOutcome.ROTATED,
            RefreshRotationOutcome.DUPLICATE -> Unit
        }

        val userId = result.userId ?: fail(RefreshFailureReason.INVALID)
        val successorRaw = if (result.outcome == RefreshRotationOutcome.ROTATED) {
            successor.rawToken
        } else {
            retryCipher.decrypt(
                result.encryptedSuccessor ?: fail(RefreshFailureReason.INVALID)
            )
        }
        val verifiedSuccessor = tokenCodec.material(successorRaw)
            ?.takeIf { it.familyKey == presented.familyKey }
            ?: fail(RefreshFailureReason.INVALID)
        val user = userRepository.findById(userId)
            ?.takeIf { it.isActive }
            ?: run {
                store.revoke(verifiedSuccessor, "user-unavailable").awaitSingle()
                metrics.familyRevoked("user_unavailable")
                fail(RefreshFailureReason.INVALID)
            }
        val refreshExpiresAt = minOf(
            result.idleExpiresAt ?: fail(RefreshFailureReason.INVALID),
            result.absoluteExpiresAt ?: fail(RefreshFailureReason.INVALID)
        )
        metrics.refresh(
            if (result.outcome == RefreshRotationOutcome.DUPLICATE) "duplicate" else "success"
        )
        return sessionResult(user, verifiedSuccessor.rawToken, refreshExpiresAt)
    }

    suspend fun revoke(rawToken: String?): Boolean {
        val token = tokenCodec.material(rawToken) ?: return false
        val revoked = store.revoke(token, "logout").awaitSingle()
        if (revoked) metrics.familyRevoked("logout")
        return revoked
    }

    private fun sessionResult(
        user: User,
        refreshToken: String,
        refreshExpiresAt: Instant
    ): RefreshSessionResult {
        val issued = jwtService.issueAccessToken(
            requireNotNull(user.id) { "User ID must be available for access-token issuance" }
        )
        return RefreshSessionResult(
            auth = AuthResponse(
                token = issued.token,
                user = user.toAuthResponse(),
                expiresAt = issued.expiresAt
            ),
            refreshToken = refreshToken,
            refreshExpiresAt = refreshExpiresAt
        )
    }

    private fun fail(reason: RefreshFailureReason): Nothing {
        metrics.refresh(reason.name.lowercase())
        throw InvalidRefreshSessionException(reason)
    }

    companion object {
        private const val MAXIMUM_CREATE_ATTEMPTS = 3
    }
}

internal fun User.toAuthResponse() = UserResponse(
    id = requireNotNull(id) { "User ID must not be null" },
    email = email,
    fullName = fullName,
    preferredCurrency = preferredCurrency,
    createdAt = createdAt
)
