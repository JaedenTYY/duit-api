package com.duit.gmail

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.provider.ProviderFailure
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import jakarta.validation.Valid
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse as OpenApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirements

@RestController
@RequestMapping("/gmail")
class GmailController(
    private val connectionService: GmailConnectionService,
    private val syncService: GmailSyncService,
    private val extractionService: GmailExtractionService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    @Value("\${gmail.frontend-url}") private val frontendUrl: String
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @GetMapping("/status")
    fun status(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<GmailStatusResponse>> =
        connectionService.status(userId).map { it.toApiResponse(exchange) }

    @PostMapping("/connect")
    fun connect(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<GmailConnectResponse>> =
        connectionService.connect(userId).map { it.toApiResponse(exchange) }

    @GetMapping("/callback")
    @SecurityRequirements
    @Operation(
        summary = "Complete Google OAuth callback",
        description = "Google redirects the browser here with code/state or error. The backend then redirects to the configured frontend completion URL."
    )
    @ApiResponses(
        value = [
            OpenApiResponse(
                responseCode = "302",
                description = "Redirect to the frontend Gmail connection result page",
                headers = [
                    Header(
                        name = "Location",
                        description = "Frontend completion URL",
                        schema = Schema(type = "string"),
                    ),
                ],
                content = [Content()]
            )
        ]
    )
    fun callback(
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
        response: ServerHttpResponse
    ): Mono<Void> {
        val completion = when {
            error != null -> Mono.error(GmailConnectionException("Google authorization was declined"))
            code.isNullOrBlank() || state.isNullOrBlank() ->
                Mono.error(GmailConnectionException("Google callback is missing required parameters"))
            else -> connectionService.completeGoogleConnection(code, state)
        }
        return completion
            .then(Mono.defer { redirect(response, "$frontendUrl?connected=true") })
            .onErrorResume { failure ->
                logger.warn("Gmail connection failed: {}", (failure as? ProviderFailure)?.reason ?: failure.javaClass.simpleName)
                redirect(response, "$frontendUrl?connected=false")
            }
    }

    @DeleteMapping("/disconnect")
    fun disconnect(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody(required = false) request: GmailDisconnectRequest?,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<GmailDisconnectResponse>> =
        connectionService.disconnect(userId, request ?: GmailDisconnectRequest())
            .map { it.toApiResponse(exchange) }

    @PostMapping("/sync")
    fun sync(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<GmailSyncResponse>> =
        rateLimitCoordinator.protect(
            RateLimitPolicyNames.GMAIL_SYNC,
            RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString()),
            // Google or the receipt reader failing should not cost the user their next check, nor should reconnecting.
            refundWhen = { it is com.duit.provider.ProviderFailure || it is GmailReconnectException }
        ) {
            syncService.sync(userId)
        }.map { it.toApiResponse(exchange) }

    @GetMapping("/extractions")
    fun extractions(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam(defaultValue = "pending") status: EmailExtractionStatus,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<List<EmailExtractionResponse>>> =
        extractionService.list(userId, status)
            .collectList()
            .map { it.toApiResponse(exchange) }

    @PostMapping("/extractions/{id}/confirm")
    fun confirm(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: ConfirmEmailExtractionRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<EmailExtractionResponse>> =
        extractionService.confirm(userId, id, request).map { it.toApiResponse(exchange) }

    @PatchMapping("/extractions/{id}/skip")
    fun skip(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<EmailExtractionResponse>> =
        extractionService.skip(userId, id).map { it.toApiResponse(exchange) }

    private fun redirect(response: ServerHttpResponse, location: String): Mono<Void> {
        response.statusCode = HttpStatus.FOUND
        response.headers.location = URI.create(location)
        return response.setComplete()
    }
}
