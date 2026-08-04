package com.duit.privacy

import com.duit.auth.RefreshCookieManager
import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.responses.ApiResponse as OpenApiResponse
import jakarta.validation.Valid
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/privacy")
class PrivacyController(
    private val exportService: PrivacyExportService,
    private val reauthenticationService: PrivacyReauthenticationService,
    private val deletionService: AccountDeletionService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver,
    private val cookieManager: RefreshCookieManager
) {
    @PostMapping("/export", produces = ["application/zip"])
    @Operation(
        summary = "Export personal data",
        description = "Requires bearer authentication, the current password, CSRF, and an approved Origin or Referer. Returns a no-store ZIP archive."
    )
    @OpenApiResponse(responseCode = "200", description = "Personal data ZIP", content = [Content(mediaType = "application/zip")])
    fun export(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: PrivacyExportRequest,
        exchange: ServerWebExchange
    ): Mono<ResponseEntity<Flux<DataBuffer>>> {
        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        val permit = rateLimitCoordinator.requireConsumedPermit(
            exchange,
            RateLimitPolicyNames.PRIVACY_EXPORT_USER,
            subject
        )
        return Mono.usingWhen(
            rateLimitCoordinator.beginAfterRateCheck(permit),
            { protected ->
                reauthenticationService.requirePasswordReactive(userId, request.currentPassword)
                    .then(exportService.create(userId))
                    .map { archive ->
                        val headers = HttpHeaders().apply {
                            contentType = ZIP_MEDIA_TYPE
                            contentDisposition = ContentDisposition.attachment().filename(archive.downloadName).build()
                            cacheControl = CacheControl.noStore().headerValue
                            set(HttpHeaders.PRAGMA, "no-cache")
                            set("X-Content-Type-Options", "nosniff")
                        }
                        ResponseEntity.ok()
                            .headers(headers)
                            .body(
                                rateLimitCoordinator.protectResponseBody(protected) {
                                    exportService.streamAndDelete(archive, exchange.response.bufferFactory())
                                }
                            )
                    }
            },
            { _ ->
                // The response-body publisher now owns the protected operation.
                Mono.empty<Void>()
            },
            { protected, _ -> rateLimitCoordinator.completeProtectedOperation(protected) },
            { rateLimitCoordinator.completeProtectedOperation(it) }
        )
    }

    @PostMapping("/delete-account")
    @Operation(
        summary = "Delete the authenticated account",
        description = "Requires bearer authentication, current-password confirmation, the exact deletion phrase, CSRF, and an approved Origin or Referer."
    )
    suspend fun deleteAccount(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: DeleteAccountRequest,
        exchange: ServerWebExchange
    ): ApiResponse<DeleteAccountResponse> {
        val subject = RateLimitSubject(
            RateLimitSubjectTypes.USER_AND_RESOURCE,
            "${userId.toString().lowercase()}|${clientIpResolver.resolve(exchange)}"
        )
        val permit = rateLimitCoordinator.requireConsumedPermit(
            exchange,
            RateLimitPolicyNames.PRIVACY_DELETE_USER_IP,
            subject
        )
        try {
            rateLimitCoordinator.protectAfterRateCheckSuspend(permit) {
                deletionService.delete(userId, request.currentPassword, request.confirmationPhrase)
            }
        } catch (error: PrivacyPostCommitException) {
            cookieManager.clear(exchange)
            throw error
        }
        cookieManager.clear(exchange)
        return DeleteAccountResponse(deleted = true).toApiResponse(exchange)
    }

    companion object {
        private val ZIP_MEDIA_TYPE = MediaType("application", "zip")
    }
}
