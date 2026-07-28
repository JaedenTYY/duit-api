package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import io.r2dbc.postgresql.api.PostgresqlException
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration

@Service
class AuthService(
    private val userRepository: UserRepository,
    private val jwtService: JwtService,
    private val clock: Clock
) {
    private val passwordEncoder = BCryptPasswordEncoder(12)

    @Transactional
    suspend fun register(request: RegisterRequest): AuthResponse {
        val normalizedEmail = EmailAddress.normalize(request.email)
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw EmailAlreadyExistsException("An account with this email already exists")
        }

        val user = try {
            userRepository.save(
                User(
                    email = normalizedEmail,
                    passwordHash = passwordEncoder.encode(request.password),
                    fullName = request.fullName.trim()
                )
            )
        } catch (ex: RuntimeException) {
            if (ex.isUsersEmailUniqueViolation()) {
                throw EmailAlreadyExistsException("An account with this email already exists")
            }
            throw ex
        }

        val issuedToken = jwtService.issueAccessToken(
            user.id ?: error("User save failed — ID was null after insert")
        )

        return AuthResponse(
            token = issuedToken.token,
            user = user.toResponse(),
            expiresAt = issuedToken.expiresAt
        )
    }

    suspend fun login(request: LoginRequest): AuthResponse {
        val normalizedEmail = EmailAddress.normalize(request.email)
        val user = userRepository.findByEmail(normalizedEmail)
            ?: throw InvalidCredentialsException("Invalid email or password")

        if (!user.isActive) {
            throw InvalidCredentialsException("This account has been deactivated")
        }

        if (!passwordEncoder.matches(request.password, user.passwordHash)) {
            throw InvalidCredentialsException("Invalid email or password")
        }

        val issuedToken = jwtService.issueAccessToken(
            user.id ?: error("User save failed — ID was null after insert")
        )

        return AuthResponse(
            token = issuedToken.token,
            user = user.toResponse(),
            expiresAt = issuedToken.expiresAt
        )
    }

    suspend fun logout(token: ValidatedAccessToken) {
        val ttlSeconds = ceilPositiveSeconds(
            Duration.between(clock.instant(), token.acceptedUntil)
        )
        if (ttlSeconds > 0) {
            jwtService.blockToken(token.jti, ttlSeconds)
        }
    }

    private fun ceilPositiveSeconds(duration: Duration): Long {
        if (duration.isZero || duration.isNegative) return 0
        return duration.seconds + if (duration.nano > 0) 1 else 0
    }

    private fun User.toResponse() = UserResponse(
        id = id ?: throw IllegalStateException("User ID must not be null after save"),
        email = email,
        fullName = fullName,
        preferredCurrency = preferredCurrency,
        createdAt = createdAt
    )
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
