package com.duit.gmail

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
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
import reactor.core.publisher.Mono
import java.net.URI
import java.util.UUID

@RestController
@RequestMapping("/gmail")
class GmailController(
    private val connectionService: GmailConnectionService,
    private val syncService: GmailSyncService,
    private val extractionService: GmailExtractionService,
    @Value("\${gmail.frontend-url}") private val frontendUrl: String
) {
    @GetMapping("/status")
    fun status(@AuthenticationPrincipal userId: UUID): Mono<ApiResponse<GmailStatusResponse>> =
        connectionService.status(userId).map { it.toApiResponse() }

    @PostMapping("/connect")
    fun connect(@AuthenticationPrincipal userId: UUID): Mono<ApiResponse<GmailConnectResponse>> =
        connectionService.connect(userId).map { it.toApiResponse() }

    @GetMapping("/callback")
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
            .then(redirect(response, "$frontendUrl?connected=true"))
            .onErrorResume { redirect(response, "$frontendUrl?connected=false") }
    }

    @DeleteMapping("/disconnect")
    fun disconnect(@AuthenticationPrincipal userId: UUID): Mono<Void> =
        connectionService.disconnect(userId)

    @PostMapping("/sync")
    fun sync(@AuthenticationPrincipal userId: UUID): Mono<ApiResponse<GmailSyncResponse>> =
        syncService.sync(userId).map { it.toApiResponse() }

    @GetMapping("/extractions")
    fun extractions(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam(defaultValue = "pending") status: EmailExtractionStatus
    ): Mono<ApiResponse<List<EmailExtractionResponse>>> =
        extractionService.list(userId, status)
            .collectList()
            .map { it.toApiResponse() }

    @PostMapping("/extractions/{id}/confirm")
    fun confirm(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @RequestBody request: ConfirmEmailExtractionRequest
    ): Mono<ApiResponse<EmailExtractionResponse>> =
        extractionService.confirm(userId, id, request).map { it.toApiResponse() }

    @PatchMapping("/extractions/{id}/skip")
    fun skip(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ): Mono<ApiResponse<EmailExtractionResponse>> =
        extractionService.skip(userId, id).map { it.toApiResponse() }

    private fun redirect(response: ServerHttpResponse, location: String): Mono<Void> {
        response.statusCode = HttpStatus.FOUND
        response.headers.location = URI.create(location)
        return response.setComplete()
    }
}
