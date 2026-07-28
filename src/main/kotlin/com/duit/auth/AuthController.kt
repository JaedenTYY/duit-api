package com.duit.auth

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/auth")  // Vite proxy strips /api prefix → backend sees /auth/**
class AuthController(private val authService: AuthService) {
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun register(
        @Valid @RequestBody request: RegisterRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> {
        return authService.register(request).toApiResponse(exchange)
    }

    @PostMapping("/login")
    suspend fun login(
        @Valid @RequestBody request: LoginRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> =
        authService.login(request).toApiResponse(exchange)

    @PostMapping("/logout")
    suspend fun logout(
        authentication: Authentication,
        exchange: ServerWebExchange
    ): ApiResponse<LogoutResponse> {
        val validatedToken = authentication.details as? ValidatedAccessToken
            ?: throw IllegalStateException("Validated access token details are unavailable")
        authService.logout(validatedToken)
        return LogoutResponse(message = "Logged out successfully").toApiResponse(exchange)
    }
}

data class LogoutResponse(val message: String)
