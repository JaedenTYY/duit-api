package com.duit.auth

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.bind.annotation.*
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes

@RestController
@RequestMapping("/auth")  // Vite proxy strips /api prefix → backend sees /auth/**
class AuthController(
    private val authService: AuthService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver
) {
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun register(
        @Valid @RequestBody request: RegisterRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> {
        val subject = authIdentity(request.email, exchange)
        return rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.REGISTER_IDENTITY,
            subject
        ) {
            authService.register(request)
        }.toApiResponse(exchange)
    }

    @PostMapping("/login")
    suspend fun login(
        @Valid @RequestBody request: LoginRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> =
        rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.LOGIN_IDENTITY,
            authIdentity(request.email, exchange)
        ) {
            authService.login(request)
        }.toApiResponse(exchange)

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

    private fun authIdentity(email: String, exchange: ServerWebExchange) =
        RateLimitSubject(
            type = RateLimitSubjectTypes.EMAIL_AND_IP,
            canonicalValue = "${EmailAddress.normalize(email)}|${clientIpResolver.resolve(exchange)}"
        )
}

data class LogoutResponse(val message: String)
