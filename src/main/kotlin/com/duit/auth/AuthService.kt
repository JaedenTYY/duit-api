package com.duit.auth

import com.duit.user.User
import com.duit.user.UserRepository
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@Service
class AuthService(
    private val userRepository: UserRepository,
    private val jwtService: JwtService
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

        val token = jwtService.generateToken(user.id ?: error("User save failed — ID was null after insert"))
        val expiresAt = Instant.now().plusSeconds(86400)

        return AuthResponse(
            token = token,
            user = user.toResponse(),
            expiresAt = expiresAt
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

        val token = jwtService.generateToken(user.id ?: error("User save failed — ID was null after insert"))
        val expiresAt = Instant.now().plusSeconds(86400)

        return AuthResponse(
            token = token,
            user = user.toResponse(),
            expiresAt = expiresAt
        )
    }

    suspend fun logout(token: String) {
        val jti = jwtService.extractJti(token)
        val expiry = jwtService.extractExpiry(token)
        val ttlSeconds = expiry.epochSecond - Instant.now().epochSecond
        if (ttlSeconds > 0) {
            jwtService.blockToken(jti, ttlSeconds)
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
