package com.duit.auth

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/auth")  // Vite proxy strips /api prefix → backend sees /auth/**
class AuthController(private val authService: AuthService) {
    private val logger = org.slf4j.LoggerFactory.getLogger(AuthController::class.java)

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun register(
        @Valid @RequestBody request: RegisterRequest
    ): ApiResponse<AuthResponse> {
        logger.info("Received registration request for: {}", request.email)
        return authService.register(request).toApiResponse()
    }

    @PostMapping("/login")
    suspend fun login(
        @Valid @RequestBody request: LoginRequest
    ): ApiResponse<AuthResponse> =
        authService.login(request).toApiResponse()

    @PostMapping("/logout")
    suspend fun logout(
        @RequestHeader("Authorization") authHeader: String,
        @AuthenticationPrincipal userId: UUID
    ): ApiResponse<LogoutResponse> {
        val token = authHeader.removePrefix("Bearer ").trim()
        authService.logout(token)
        return LogoutResponse(message = "Logged out successfully").toApiResponse()
    }
}

data class LogoutResponse(val message: String)
