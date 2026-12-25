package com.duit.auth

import com.duit.email.AzureEmailClient
import com.duit.privacy.LegalDocumentService
import com.duit.user.User
import com.duit.user.UserRepository
import io.r2dbc.postgresql.api.PostgresqlException
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Clock
import java.time.Duration

@Service
class AuthService(
    private val userRepository: UserRepository,
    private val jwtService: JwtService,
    private val refreshSessionService: RefreshSessionService,
    private val passwordEncoder: PasswordEncoder,
    private val legalDocuments: LegalDocumentService,
    private val email: AzureEmailClient,
    private val beta: BetaAccess,
    private val clock: Clock
) {
    /** Null when the person must confirm their email or wait for an approval first. */
    @Transactional
    suspend fun register(request: RegisterRequest): RefreshSessionResult? {
        val normalizedEmail = EmailAddress.normalize(request.email)
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw EmailAlreadyExistsException("An account with this email already exists")
        }

        val user = try {
            userRepository.save(
                User(
                    email = normalizedEmail,
                    passwordHash = encodePassword(request.password),
                    fullName = request.fullName.trim(),
                    // Only an open copy of Duit with no email to confirm through, such as a local one, lets people straight in.
                    approvedAt = if (beta.inviteOnly || email.enabled) null else clock.instant()
                )
            )
        } catch (ex: RuntimeException) {
            if (ex.isUsersEmailUniqueViolation()) {
                throw EmailAlreadyExistsException("An account with this email already exists")
            }
            throw ex
        }
        // Same transaction as the account: no account without both confirmations, and none recorded without an account.
        legalDocuments.confirm(requireNotNull(user.id), request)

        return if (user.approvedAt == null) null else refreshSessionService.start(user)
    }

    suspend fun login(request: LoginRequest): RefreshSessionResult {
        val normalizedEmail = EmailAddress.normalize(request.email)
        val user = userRepository.findByEmail(normalizedEmail)
            ?: throw InvalidCredentialsException("Invalid email or password")

        if (!user.isActive) {
            throw InvalidCredentialsException("This account has been deactivated")
        }

        if (!matchesPassword(request.password, user.passwordHash)) {
            throw InvalidCredentialsException("Invalid email or password")
        }

        // After the password, so only the account's own person learns that it is waiting.
        if (user.approvedAt == null) {
            throw if (user.emailConfirmedAt == null && email.enabled) EmailNotConfirmedException() else WaitingForApprovalException()
        }

        return refreshSessionService.start(user)
    }

    suspend fun refresh(rawRefreshToken: String?, requestId: java.util.UUID): RefreshSessionResult =
        refreshSessionService.refresh(rawRefreshToken, requestId)

    suspend fun logout(
        rawRefreshToken: String?,
        accessToken: ValidatedAccessToken?
    ) {
        refreshSessionService.revoke(rawRefreshToken)
        if (accessToken != null) {
            val ttlSeconds = ceilPositiveSeconds(
                Duration.between(clock.instant(), accessToken.acceptedUntil)
            )
            if (ttlSeconds > 0) {
                jwtService.blockToken(accessToken.jti, ttlSeconds)
            }
        }
    }

    private fun ceilPositiveSeconds(duration: Duration): Long {
        if (duration.isZero || duration.isNegative) return 0
        return duration.seconds + if (duration.nano > 0) 1 else 0
    }

    private suspend fun encodePassword(password: String): String =
        Mono.fromCallable { passwordEncoder.encode(password) }
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()

    private suspend fun matchesPassword(password: String, encoded: String): Boolean =
        Mono.fromCallable { passwordEncoder.matches(password, encoded) }
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()

}

private fun Throwable.isUsersEmailUniqueViolation(): Boolean =
    generateSequence(this) { it.cause }
        .filterIsInstance<PostgresqlException>()
        .any { exception ->
            exception.errorDetails.code == UNIQUE_VIOLATION_SQL_STATE &&
                exception.errorDetails.constraintName.orElse(null) == USERS_EMAIL_CONSTRAINT
        }

private const val UNIQUE_VIOLATION_SQL_STATE = "23505"
private const val USERS_EMAIL_CONSTRAINT = "users_email_key"

class EmailAlreadyExistsException(message: String) : RuntimeException(message)
class InvalidCredentialsException(message: String) : RuntimeException(message)
