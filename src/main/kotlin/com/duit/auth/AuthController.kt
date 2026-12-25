package com.duit.auth

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.email.AzureEmailClient
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.security.web.server.csrf.CsrfToken
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.bind.annotation.*
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import kotlinx.coroutines.reactor.awaitSingle
import reactor.core.publisher.Mono
import java.util.Optional
import java.util.UUID
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirements

@RestController
@RequestMapping("/auth")  // Vite proxy strips /api prefix → backend sees /auth/**
class AuthController(
    private val authService: AuthService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver,
    private val refreshCookieManager: RefreshCookieManager,
    private val passwordResetService: PasswordResetService,
    private val accountAccess: AccountAccessService,
    private val email: AzureEmailClient
) {
    @GetMapping("/csrf")
    @SecurityRequirements
    @Operation(
        summary = "Bootstrap CSRF protection",
        description = "Returns the masked CSRF token used by refresh and logout. " +
            "The matching HttpOnly CSRF cookie is set by the server."
    )
    suspend fun csrf(exchange: ServerWebExchange): ApiResponse<CsrfBootstrapResponse> {
        val token = exchange
            .getAttribute<Mono<CsrfToken>>(CsrfToken::class.java.name)
            ?.awaitSingle()
            ?: throw IllegalStateException("CSRF token is unavailable")
        return CsrfBootstrapResponse(
            headerName = token.headerName,
            token = token.token
        ).toApiResponse(exchange)
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @SecurityRequirements
    @Operation(
        summary = "Ask to join",
        description = "While Duit is invite-only this makes an account that cannot sign in until the email address is " +
            "confirmed and an approver lets the person in. Otherwise it starts a browser session like signing in does."
    )
    suspend fun register(
        @Valid @RequestBody request: RegisterRequest,
        exchange: ServerWebExchange
    ): ApiResponse<RegistrationResponse> {
        val subject = authIdentity(request.email, exchange)
        val session = rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.REGISTER_IDENTITY,
            subject
        ) {
            Optional.ofNullable(authService.register(request))
        }.orElse(null)
        if (session == null) {
            // After the transaction, so a sign-up that failed never sends a link.
            accountAccess.requestLink(request.email)
            val status = if (email.enabled) RegistrationStatus.confirm_email else RegistrationStatus.waiting
            return RegistrationResponse(status, null).toApiResponse(exchange)
        }
        refreshCookieManager.write(exchange, session)
        return RegistrationResponse(RegistrationStatus.signed_in, session.auth).toApiResponse(exchange)
    }

    @PostMapping("/login")
    @SecurityRequirements
    @Operation(
        summary = "Authenticate and start a browser session",
        description = "Returns a short-lived access token and sets an opaque HttpOnly refresh cookie. " +
            "The refresh token is never returned in JSON."
    )
    suspend fun login(
        @Valid @RequestBody request: LoginRequest,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> {
        val session = rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.LOGIN_IDENTITY,
            authIdentity(request.email, exchange)
        ) {
            authService.login(request)
        }
        refreshCookieManager.write(exchange, session)
        return session.auth.toApiResponse(exchange)
    }

    @PostMapping("/refresh")
    @SecurityRequirements
    @Operation(
        summary = "Rotate the browser refresh session",
        description = "Requires the host-only refresh cookie, the CSRF header obtained from /auth/csrf, " +
            "an approved Origin or Referer, and a canonical X-Refresh-Request-ID. " +
            "A successful response rotates the refresh cookie and returns a new short-lived access token."
    )
    suspend fun refresh(
        @RequestHeader(REFRESH_REQUEST_ID_HEADER) refreshRequestId: String,
        exchange: ServerWebExchange
    ): ApiResponse<AuthResponse> {
        val requestId = parseRefreshRequestId(refreshRequestId)
        val session = authService.refresh(refreshCookieManager.read(exchange), requestId)
        refreshCookieManager.write(exchange, session)
        return session.auth.toApiResponse(exchange)
    }

    @PostMapping("/logout")
    @SecurityRequirements
    @Operation(
        summary = "Revoke and clear the browser session",
        description = "Works without a valid access token. Requires the refresh cookie, CSRF header, " +
            "and an approved Origin or Referer. The operation is idempotent and clears session cookies."
    )
    suspend fun logout(
        authentication: Authentication?,
        exchange: ServerWebExchange
    ): ApiResponse<LogoutResponse> {
        val validatedToken = authentication?.details as? ValidatedAccessToken
        return try {
            authService.logout(refreshCookieManager.read(exchange), validatedToken)
            LogoutResponse(message = "Logged out successfully").toApiResponse(exchange)
        } finally {
            refreshCookieManager.clear(exchange)
        }
    }

    @PostMapping("/password-reset/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @SecurityRequirements
    @Operation(
        summary = "Email a password reset link",
        description = "Gives the same answer whether or not the email has an account."
    )
    suspend fun requestPasswordReset(
        @Valid @RequestBody request: PasswordResetLinkRequest,
        exchange: ServerWebExchange
    ): ApiResponse<PasswordResetResponse> =
        rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.PASSWORD_RESET_EMAIL,
            RateLimitSubject(RateLimitSubjectTypes.EMAIL, EmailAddress.normalize(request.email))
        ) {
            passwordResetService.requestLink(request.email)
            PasswordResetResponse("If that email has a Duit account, a reset link is on its way")
        }.toApiResponse(exchange)

    @PostMapping("/password-reset/confirm")
    @SecurityRequirements
    @Operation(
        summary = "Set a new password with a reset link",
        description = "The link works once. Every existing session is signed out, and the user signs in again."
    )
    suspend fun resetPassword(
        @Valid @RequestBody request: PasswordResetRequest,
        exchange: ServerWebExchange
    ): ApiResponse<PasswordResetResponse> {
        passwordResetService.notifyChanged(passwordResetService.reset(request.token, request.password))
        return PasswordResetResponse("Password changed. Sign in with the new password").toApiResponse(exchange)
    }

    @PostMapping("/email-confirmation/request")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirements
    @Operation(
        operationId = "requestEmailConfirmation",
        summary = "Email the confirmation link again",
        description = "Gives the same answer whether or not the email is waiting to be confirmed."
    )
    suspend fun requestEmailConfirmation(@Valid @RequestBody request: PasswordResetLinkRequest) =
        rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.PASSWORD_RESET_EMAIL,
            // Its own bucket, so asking for this link never uses up someone's password resets.
            RateLimitSubject(RateLimitSubjectTypes.EMAIL, "confirm|${EmailAddress.normalize(request.email)}")
        ) { accountAccess.requestLink(request.email) }

    @PostMapping("/email-confirmation/confirm")
    @SecurityRequirements
    @Operation(operationId = "confirmEmail", summary = "Confirm an email address with the link that was sent to it")
    suspend fun confirmEmail(
        @Valid @RequestBody request: EmailConfirmationRequest,
        exchange: ServerWebExchange
    ): ApiResponse<EmailConfirmationResponse> =
        EmailConfirmationResponse(accountAccess.confirm(request.token)).toApiResponse(exchange)

    private fun authIdentity(email: String, exchange: ServerWebExchange) =
        RateLimitSubject(
            type = RateLimitSubjectTypes.EMAIL_AND_IP,
            canonicalValue = "${EmailAddress.normalize(email)}|${clientIpResolver.resolve(exchange)}"
        )

    private fun parseRefreshRequestId(value: String): UUID {
        require(value.length == 36) { "Refresh request ID must be a canonical UUID" }
        val parsed = UUID.fromString(value)
        require(parsed != UUID(0, 0)) { "Refresh request ID must not be nil" }
        require(parsed.toString().equals(value, ignoreCase = true)) {
            "Refresh request ID must be canonical"
        }
        return parsed
    }

    companion object {
        const val REFRESH_REQUEST_ID_HEADER = "X-Refresh-Request-ID"
    }
}

data class LogoutResponse(val message: String)
data class PasswordResetResponse(val message: String)
data class CsrfBootstrapResponse(
    val headerName: String,
    val token: String
)
