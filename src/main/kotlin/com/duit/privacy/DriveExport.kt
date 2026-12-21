package com.duit.privacy

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.provider.ProviderHttp
import com.duit.provider.providerCall
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse as OpenApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class DriveExportStartResponse(val authorizationUrl: String)

class DriveExportException(message: String) : RuntimeException(message)

/**
 * Copies the user's transactions into a new Google Sheet in their own Drive.
 * Google's access token is used for this one upload and never stored, so Duit keeps no Drive access.
 */
@Service
class DriveExportService(
    private val redis: ReactiveStringRedisTemplate,
    private val repository: PrivacyExportRepository,
    private val drive: GoogleDriveClient,
    private val clock: Clock
) {
    fun start(userId: UUID): Mono<DriveExportStartResponse> {
        val state = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        return redis.opsForValue().set(key(state), userId.toString(), Duration.ofMinutes(10))
            .flatMap { stored ->
                if (stored) Mono.fromCallable { DriveExportStartResponse(drive.authorizationUrl(state)) }
                else Mono.error(DriveExportException("Unable to start the Drive export"))
            }
    }

    /** Returns the new Sheet's file id. */
    fun complete(code: String, state: String): Mono<String> =
        redis.opsForValue().getAndDelete(key(state))
            .switchIfEmpty(Mono.error(DriveExportException("Drive export link is invalid or expired")))
            .map(UUID::fromString)
            .flatMap { userId ->
                repository.transactions(userId).take(MAX_ROWS + 1L).collectList().flatMap { rows ->
                    // shortcut: one simple upload caps the Sheet at MAX_ROWS; switch to a resumable upload if users pass it.
                    if (rows.size > MAX_ROWS) Mono.error(DriveExportException("Too many transactions for one Sheet"))
                    else drive.exchangeCode(code).flatMap { token ->
                        drive.uploadSheet(token, "Duit expenses ${clock.instant().atZone(ZONE).toLocalDate()}", sheet(rows))
                    }
                }
            }

    private fun key(state: String) = "drive:oauth-state:$state"

    companion object {
        const val MAX_ROWS = 10_000
        // Duit is for Malaysian users; a Sheet reads best in their own time.
        private val ZONE = ZoneId.of("Asia/Kuala_Lumpur")
        private val WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        fun sheet(rows: List<ExportTransaction>): String =
            CsvSecurity.row("Date", "Merchant", "Category", "Description", "Amount (MYR)", "Currency", "Original amount", "Source") +
                rows.joinToString("") { row ->
                    CsvSecurity.row(
                        WHEN.format(row.occurredAt.atZone(ZONE)),
                        row.merchant,
                        row.category,
                        row.description,
                        row.amountMyr.toPlainString(),
                        row.currency,
                        row.amount.toPlainString(),
                        row.source
                    )
                }
    }
}

@Service
class GoogleDriveClient(
    // Drive uses the same Google OAuth client as Gmail, with its own redirect URI.
    @Value("\${gmail.client-id:}") private val clientId: String,
    @Value("\${gmail.client-secret:}") private val clientSecret: String,
    @Value("\${drive.redirect-uri}") private val redirectUri: String,
    @Value("\${gmail.oauth-base-url:https://oauth2.googleapis.com}") private val oauthBaseUrl: String,
    @Value("\${drive.upload-base-url:https://www.googleapis.com}") private val uploadBaseUrl: String,
    private val objectMapper: ObjectMapper
) {
    private val webClient = ProviderHttp.client(retry = false, seconds = 20)

    fun authorizationUrl(state: String): String {
        requireConfigured()
        return UriComponentsBuilder.fromUriString("https://accounts.google.com/o/oauth2/v2/auth")
            .queryParam("client_id", clientId)
            .queryParam("redirect_uri", redirectUri)
            .queryParam("response_type", "code")
            .queryParam("scope", DRIVE_FILE_SCOPE)
            .queryParam("access_type", "online")
            .queryParam("include_granted_scopes", "false")
            .queryParam("state", state)
            .build().encode().toUriString()
    }

    fun exchangeCode(code: String): Mono<String> {
        requireConfigured()
        val form = LinkedMultiValueMap<String, String>().apply {
            add("client_id", clientId)
            add("client_secret", clientSecret)
            add("code", code)
            add("grant_type", "authorization_code")
            add("redirect_uri", redirectUri)
        }
        return webClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/token")
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(DriveTokenResponse::class.java)
            .providerCall(15)
            .map { it.accessToken.takeIf(String::isNotBlank) ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
    }

    /** Uploads [csv] and has Google convert it to a Sheet. Returns the new file's id. */
    fun uploadSheet(accessToken: String, name: String, csv: String): Mono<String> {
        val boundary = "duit-${UUID.randomUUID()}"
        val metadata = objectMapper.writeValueAsString(mapOf("name" to name, "mimeType" to SHEET_MIME_TYPE))
        val body = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: text/csv; charset=UTF-8\r\n\r\n$csv\r\n--$boundary--\r\n"
        return webClient.post()
            .uri("${uploadBaseUrl.trimEnd('/')}/upload/drive/v3/files?uploadType=multipart&fields=id")
            .headers { it.setBearerAuth(accessToken) }
            .contentType(MediaType.parseMediaType("multipart/related; boundary=$boundary"))
            .bodyValue(body.toByteArray(Charsets.UTF_8))
            .retrieve()
            .bodyToMono(DriveFileResponse::class.java)
            .providerCall(20)
            .map { it.id.takeIf { id -> FILE_ID.matches(id) } ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
    }

    private fun requireConfigured() {
        if (clientId.isBlank() || clientSecret.isBlank()) throw DriveExportException("Google OAuth client is not configured")
    }

    companion object {
        // Lets Duit see only the files it creates, never the rest of the user's Drive.
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val SHEET_MIME_TYPE = "application/vnd.google-apps.spreadsheet"
        val FILE_ID = Regex("[A-Za-z0-9_-]{10,200}")
    }
}

data class DriveTokenResponse(@JsonProperty("access_token") val accessToken: String)

data class DriveFileResponse(val id: String)

@RestController
@RequestMapping("/drive")
class DriveExportController(
    private val service: DriveExportService,
    @Value("\${drive.frontend-url}") private val frontendUrl: String
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @PostMapping("/export")
    @Operation(operationId = "startDriveExport", summary = "Start a Google Drive export", description = "Returns the Google URL where the user allows Duit to create one Sheet.")
    fun start(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<DriveExportStartResponse>> =
        service.start(userId).map { it.toApiResponse(exchange) }

    @GetMapping("/callback")
    @SecurityRequirements
    @Operation(
        operationId = "completeDriveExport",
        summary = "Complete Google Drive export",
        description = "Google redirects the browser here with code/state or error. The backend uploads the Sheet, then redirects to the frontend."
    )
    @ApiResponses(
        value = [
            OpenApiResponse(
                responseCode = "302",
                description = "Redirect to the frontend with the export result",
                headers = [Header(name = "Location", description = "Frontend completion URL", schema = Schema(type = "string"))],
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
        val upload = when {
            error != null -> Mono.error(DriveExportException("Google authorization was declined"))
            code.isNullOrBlank() || state.isNullOrBlank() -> Mono.error(DriveExportException("Google callback is missing required parameters"))
            else -> service.complete(code, state)
        }
        return upload
            .flatMap { fileId -> redirect(response, "$frontendUrl?drive=saved&file=$fileId") }
            .onErrorResume { failure ->
                logger.warn("Drive export failed: {}", (failure as? ProviderFailure)?.reason ?: failure.javaClass.simpleName)
                redirect(response, "$frontendUrl?drive=failed")
            }
    }

    private fun redirect(response: ServerHttpResponse, location: String): Mono<Void> {
        response.statusCode = HttpStatus.FOUND
        response.headers.location = URI.create(location)
        return response.setComplete()
    }
}
