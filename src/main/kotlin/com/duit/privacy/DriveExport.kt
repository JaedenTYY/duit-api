package com.duit.privacy

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.gmail.GmailTokenEncryptionService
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

/** Google's token endpoint refused the stored refresh token: the user revoked access or it expired. */
class DriveReconnectException : RuntimeException("Reconnect Google Drive")

/** What a Google redirect to /drive/callback finished: a Sheet export, or connecting Drive for receipts. */
sealed interface DriveCallbackResult {
    data class Saved(val fileId: String) : DriveCallbackResult
    data object Connected : DriveCallbackResult
}

/**
 * Copies the user's transactions into a new Google Sheet in their own Drive, and connects Drive for receipt photos.
 * An export's access token is used for that one upload and never stored. Connecting stores only the
 * encrypted refresh token, which the user can disconnect at any time.
 */
@Service
class DriveExportService(
    private val redis: ReactiveStringRedisTemplate,
    private val repository: PrivacyExportRepository,
    private val drive: GoogleDriveClient,
    private val connections: DriveConnectionRepository,
    private val encryption: GmailTokenEncryptionService,
    private val clock: Clock
) {
    fun start(userId: UUID): Mono<DriveExportStartResponse> = authorize(userId, EXPORT, offline = false)

    fun connect(userId: UUID): Mono<DriveExportStartResponse> = authorize(userId, CONNECT, offline = true)

    private fun authorize(userId: UUID, purpose: String, offline: Boolean): Mono<DriveExportStartResponse> {
        val state = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        return redis.opsForValue().set(key(state), "$purpose:$userId", Duration.ofMinutes(10))
            .flatMap { stored ->
                if (stored) Mono.fromCallable { DriveExportStartResponse(drive.authorizationUrl(state, offline)) }
                else Mono.error(DriveExportException("Unable to start Google Drive"))
            }
    }

    fun complete(code: String, state: String): Mono<DriveCallbackResult> =
        redis.opsForValue().getAndDelete(key(state))
            .switchIfEmpty(Mono.error(DriveExportException("Drive link is invalid or expired")))
            .flatMap { value ->
                val userId = UUID.fromString(value.substringAfter(':'))
                when (value.substringBefore(':')) {
                    EXPORT -> export(code, userId).map { DriveCallbackResult.Saved(it) }
                    CONNECT -> drive.exchangeCode(code).flatMap { token ->
                        val refresh = token.refreshToken?.takeIf(String::isNotBlank)
                            ?: return@flatMap Mono.error(DriveExportException("Google returned no lasting access"))
                        connections.save(userId, encryption.encrypt(refresh)).thenReturn(DriveCallbackResult.Connected)
                    }
                    else -> Mono.error(DriveExportException("Drive link is invalid or expired"))
                }
            }

    /** Returns the new Sheet's file id. */
    private fun export(code: String, userId: UUID): Mono<String> =
        repository.transactions(userId).take(MAX_ROWS + 1L).collectList().flatMap { rows ->
            // shortcut: one simple upload caps the Sheet at MAX_ROWS; switch to a resumable upload if users pass it.
            if (rows.size > MAX_ROWS) Mono.error(DriveExportException("Too many transactions for one Sheet"))
            else drive.exchangeCode(code).flatMap { token ->
                drive.folderPath(token.accessToken, listOf(DUIT_FOLDER)).flatMap { folder ->
                    drive.uploadSheet(token.accessToken, "Duit expenses ${clock.instant().atZone(ZONE).toLocalDate()}", sheet(rows), folder)
                }
            }
        }

    private fun key(state: String) = "drive:oauth-state:$state"

    companion object {
        const val MAX_ROWS = 10_000
        const val DUIT_FOLDER = "Duit"
        private const val EXPORT = "export"
        private const val CONNECT = "connect"
        // Duit is for Malaysian users; a Sheet reads best in their own time.
        val ZONE: ZoneId = ZoneId.of("Asia/Kuala_Lumpur")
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

    private val revocationClient = ProviderHttp.client(retry = false, seconds = 5, rawErrors = true)

    /** [offline] asks for a refresh token, so receipts can be saved later without the user present. */
    fun authorizationUrl(state: String, offline: Boolean = false): String {
        requireConfigured()
        val url = UriComponentsBuilder.fromUriString("https://accounts.google.com/o/oauth2/v2/auth")
            .queryParam("client_id", clientId)
            .queryParam("redirect_uri", redirectUri)
            .queryParam("response_type", "code")
            .queryParam("scope", DRIVE_FILE_SCOPE)
            .queryParam("access_type", if (offline) "offline" else "online")
            .queryParam("include_granted_scopes", "false")
            .queryParam("state", state)
        // Google only returns a refresh token on a fresh consent.
        if (offline) url.queryParam("prompt", "consent")
        return url.build().encode().toUriString()
    }

    fun exchangeCode(code: String): Mono<DriveTokenResponse> {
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
            .map { it.takeIf { token -> token.accessToken.isNotBlank() } ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
    }

    /** Swaps a stored refresh token for a short-lived access token. */
    fun refresh(refreshToken: String): Mono<String> {
        requireConfigured()
        val form = LinkedMultiValueMap<String, String>().apply {
            add("client_id", clientId)
            add("client_secret", clientSecret)
            add("refresh_token", refreshToken)
            add("grant_type", "refresh_token")
        }
        return webClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/token")
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(DriveTokenResponse::class.java)
            .providerCall(15)
            .map { it.accessToken.takeIf(String::isNotBlank) ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
            .onErrorMap { error ->
                // invalid_grant (400): revoked, or expired after 7 days while the Google app is in Testing.
                // 401 is invalid_client: Duit's own secret is wrong, which says nothing about the user's access.
                if (error is ProviderFailure && error.status == 400) DriveReconnectException()
                else error
            }
    }

    fun revoke(refreshToken: String): Mono<Void> {
        val form = LinkedMultiValueMap<String, String>().apply { add("token", refreshToken) }
        return revocationClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/revoke")
            .body(BodyInserters.fromFormData(form))
            .exchangeToMono { it.releaseBody() }
    }

    /** Finds or makes each folder of [names] in turn, from My Drive down. Returns the last folder's id. */
    fun folderPath(accessToken: String, names: List<String>): Mono<String> =
        names.fold(Mono.just("root")) { parent, name -> parent.flatMap { folder(accessToken, name, it) } }

    // shortcut: two uploads at the same moment can each make the folder; Drive allows twins. Merge them if users hit it.
    private fun folder(accessToken: String, name: String, parent: String): Mono<String> {
        // Folder names are Duit's own (never user text), so the query needs no escaping.
        val query = "name = '$name' and mimeType = '$FOLDER_MIME_TYPE' and '$parent' in parents and trashed = false"
        val list = UriComponentsBuilder.fromUriString("${uploadBaseUrl.trimEnd('/')}/drive/v3/files")
            .queryParam("q", "{q}").queryParam("fields", "files(id)").queryParam("pageSize", 1)
            .encode().buildAndExpand(query).toUri()
        return webClient.get().uri(list)
            .headers { it.setBearerAuth(accessToken) }
            .retrieve()
            .bodyToMono(DriveFileList::class.java)
            .providerCall(15)
            .flatMap { found ->
                found.files.firstOrNull()?.let { Mono.just(validId(it.id)) } ?: webClient.post()
                    .uri("${uploadBaseUrl.trimEnd('/')}/drive/v3/files?fields=id")
                    .headers { it.setBearerAuth(accessToken) }
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(mapOf("name" to name, "mimeType" to FOLDER_MIME_TYPE, "parents" to listOf(parent)))
                    .retrieve()
                    .bodyToMono(DriveFileResponse::class.java)
                    .providerCall(15)
                    .map { validId(it.id) }
            }
    }

    /** Uploads [csv] into [folderId] and has Google convert it to a Sheet. Returns the new file's id. */
    fun uploadSheet(accessToken: String, name: String, csv: String, folderId: String): Mono<String> =
        upload(accessToken, mapOf("name" to name, "mimeType" to SHEET_MIME_TYPE, "parents" to listOf(folderId)), "text/csv; charset=UTF-8", csv.toByteArray(Charsets.UTF_8))

    /** Uploads [bytes] as-is into [folderId]. Returns the new file's id. */
    fun uploadFile(accessToken: String, name: String, contentType: String, bytes: ByteArray, folderId: String): Mono<String> =
        upload(accessToken, mapOf("name" to name, "parents" to listOf(folderId)), contentType, bytes)

    private fun upload(accessToken: String, metadata: Map<String, Any>, contentType: String, bytes: ByteArray): Mono<String> {
        val boundary = "duit-${UUID.randomUUID()}"
        val head = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n${objectMapper.writeValueAsString(metadata)}\r\n" +
            "--$boundary\r\nContent-Type: $contentType\r\n\r\n"
        val body = head.toByteArray(Charsets.UTF_8) + bytes + "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        return webClient.post()
            .uri("${uploadBaseUrl.trimEnd('/')}/upload/drive/v3/files?uploadType=multipart&fields=id")
            .headers { it.setBearerAuth(accessToken) }
            .contentType(MediaType.parseMediaType("multipart/related; boundary=$boundary"))
            .bodyValue(body)
            .retrieve()
            .bodyToMono(DriveFileResponse::class.java)
            .providerCall(20)
            .map { validId(it.id) }
    }

    private fun validId(id: String) = id.takeIf { FILE_ID.matches(it) } ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)

    private fun requireConfigured() {
        if (clientId.isBlank() || clientSecret.isBlank()) throw DriveExportException("Google OAuth client is not configured")
    }

    companion object {
        // Lets Duit see only the files it creates, never the rest of the user's Drive.
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val SHEET_MIME_TYPE = "application/vnd.google-apps.spreadsheet"
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        val FILE_ID = Regex("[A-Za-z0-9_-]{10,200}")
    }
}

data class DriveTokenResponse(
    @JsonProperty("access_token") val accessToken: String,
    @JsonProperty("refresh_token") val refreshToken: String? = null
)

data class DriveFileResponse(val id: String)

data class DriveFileList(val files: List<DriveFileResponse> = emptyList())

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
        description = "Google redirects the browser here with code/state or error. The backend uploads the Sheet or stores the Drive connection, then redirects to the frontend."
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
        val result = when {
            error != null -> Mono.error(DriveExportException("Google authorization was declined"))
            code.isNullOrBlank() || state.isNullOrBlank() -> Mono.error(DriveExportException("Google callback is missing required parameters"))
            else -> service.complete(code, state)
        }
        return result
            .flatMap {
                when (it) {
                    is DriveCallbackResult.Saved -> redirect(response, "$frontendUrl?drive=saved&file=${it.fileId}")
                    DriveCallbackResult.Connected -> redirect(response, "$frontendUrl?drive=connected")
                }
            }
            .onErrorResume { failure ->
                logger.warn("Drive callback failed: {}", (failure as? ProviderFailure)?.reason ?: failure.javaClass.simpleName)
                redirect(response, "$frontendUrl?drive=failed")
            }
    }

    private fun redirect(response: ServerHttpResponse, location: String): Mono<Void> {
        response.statusCode = HttpStatus.FOUND
        response.headers.location = URI.create(location)
        return response.setComplete()
    }
}
