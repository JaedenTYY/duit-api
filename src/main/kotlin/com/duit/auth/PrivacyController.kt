package com.duit.auth

import com.duit.ratelimit.ClientIpResolver
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import jakarta.validation.Valid
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.nio.file.Files
import java.util.UUID

@RestController
@RequestMapping("/privacy")
class PrivacyController(
    private val privacyService: PrivacyService,
    private val exportService: ExportService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val clientIpResolver: ClientIpResolver
) {

    @PostMapping("/export")
    suspend fun exportData(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: ExportRequest,
        exchange: ServerWebExchange
    ): ResponseEntity<Resource> {
        val ip = clientIpResolver.resolve(exchange)
        return rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.PRIVACY_EXPORT_USER, 
            RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        ) {
            if (!privacyService.verifyPassword(userId, request.currentPassword)) {
                return@protectSuspend ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
            }

            val tempFile = exportService.exportUserData(userId).awaitSingle()
            val resource = FileSystemResource(tempFile)

            val headers = HttpHeaders()
            headers.add(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"duit-data-export.zip\"")
            headers.add(HttpHeaders.CONTENT_TYPE, "application/zip")

            ResponseEntity.ok()
                .headers(headers)
                .contentLength(tempFile.toFile().length())
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(resource)
        }
    }

    @PostMapping("/delete-account")
    suspend fun deleteAccount(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: DeleteAccountRequest,
        exchange: ServerWebExchange
    ): ResponseEntity<Void> {
        val ip = clientIpResolver.resolve(exchange)
        return rateLimitCoordinator.protectSuspend(
            RateLimitPolicyNames.PRIVACY_DELETE_USER_IP, 
            RateLimitSubject(RateLimitSubjectTypes.IP, ip)
        ) {
            val success = privacyService.deleteAccount(userId, request)
            if (!success) {
                return@protectSuspend ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
            }

            ResponseEntity.noContent().build()
        }
    }
}
