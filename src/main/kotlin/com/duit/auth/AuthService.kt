package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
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
        if (userRepository.existsByEmail(request.email)) {
            throw EmailAlreadyExistsException("An account with this email already exists")
        }

        val user = userRepository.save(
            User(
                email = request.email.lowercase().trim(),
                passwordHash = passwordEncoder.encode(request.password),
                fullName = request.fullName.trim()
            )
        )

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
        val user = userRepository.findByEmail(request.email.lowercase().trim())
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
        val ttlSeconds = Duration.between(clock.instant(), token.expiresAt).seconds
        if (ttlSeconds > 0) {
            jwtService.blockToken(token.jti, ttlSeconds)
        }
    }

    private fun User.toResponse() = UserResponse(
        id = id ?: throw IllegalStateException("User ID must not be null after save"),
        email = email,
        fullName = fullName,
        preferredCurrency = preferredCurrency,
        createdAt = createdAt
    )
}

class EmailAlreadyExistsException(message: String) : RuntimeException(message)
class InvalidCredentialsException(message: String) : RuntimeException(message)
