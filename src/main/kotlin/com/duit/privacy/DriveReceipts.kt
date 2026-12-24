package com.duit.privacy

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.gmail.GmailConnectionException
import com.duit.gmail.GmailTokenEncryptionService
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import com.duit.receipt.ExtractedReceiptData
import com.duit.receipt.ReceiptProcessingException
import com.duit.receipt.ReceiptService
import com.duit.receipt.ReceiptUploadReader
import com.duit.transaction.TransactionNotFoundException
import com.duit.transaction.TransactionService
import com.fasterxml.jackson.databind.ObjectMapper
import io.r2dbc.postgresql.codec.Json
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePart
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class DriveStatusResponse(val connected: Boolean)

data class DriveReceiptResponse(
    @field:Schema(description = "saved: in Drive. not_connected: Drive is off. reconnect: Google access ended; connect Drive again.", allowableValues = ["saved", "not_connected", "reconnect"])
    val status: String,
    val fileId: String? = null
)

@Repository
class DriveConnectionRepository(private val db: DatabaseClient) {
    fun encryptedToken(userId: UUID): Mono<String> =
        db.sql("SELECT encrypted_refresh_token FROM drive_connections WHERE user_id = :userId")
            .bind("userId", userId)
            .map { row, _ -> requireNotNull(row.get("encrypted_refresh_token", String::class.java)) }
            .one()

    fun save(userId: UUID, encryptedToken: String): Mono<Void> =
        db.sql(
            """
            INSERT INTO drive_connections (user_id, encrypted_refresh_token) VALUES (:userId, :token)
            ON CONFLICT (user_id) DO UPDATE SET encrypted_refresh_token = EXCLUDED.encrypted_refresh_token, connected_at = NOW()
            """.trimIndent()
        ).bind("userId", userId).bind("token", encryptedToken).fetch().rowsUpdated().then()

    /** Only while it still holds [encryptedToken], so a connection the user has just renewed is kept. */
    fun delete(userId: UUID, encryptedToken: String): Mono<Long> =
        db.sql("DELETE FROM drive_connections WHERE user_id = :userId AND encrypted_refresh_token = :token")
            .bind("userId", userId).bind("token", encryptedToken).fetch().rowsUpdated()

    fun receipt(extractionId: UUID, userId: UUID): Mono<DriveReceiptSource> =
        db.sql(
            """
            SELECT image_hash, status, extracted_data, transaction_id, transaction_occurred_at, created_at, drive_file_id
            FROM receipt_extractions WHERE id = :id AND user_id = :userId
            """.trimIndent()
        ).bind("id", extractionId).bind("userId", userId)
            .map { row, _ ->
                DriveReceiptSource(
                    imageHash = row.get("image_hash", String::class.java),
                    status = requireNotNull(row.get("status", String::class.java)),
                    extractedData = requireNotNull(row.get("extracted_data", Json::class.java)).asString(),
                    transactionId = row.get("transaction_id", UUID::class.java),
                    transactionOccurredAt = row.get("transaction_occurred_at", Instant::class.java),
                    createdAt = requireNotNull(row.get("created_at", Instant::class.java)),
                    driveFileId = row.get("drive_file_id", String::class.java)
                )
            }
            .one()

    /** Returns the id Drive holds for this receipt: [fileId], or the one a parallel upload stored first. */
    fun markSaved(extractionId: UUID, userId: UUID, fileId: String): Mono<String> =
        db.sql("UPDATE receipt_extractions SET drive_file_id = COALESCE(drive_file_id, :fileId) WHERE id = :id AND user_id = :userId RETURNING drive_file_id")
            .bind("fileId", fileId).bind("id", extractionId).bind("userId", userId)
            .map { row, _ -> requireNotNull(row.get("drive_file_id", String::class.java)) }
            .one()
}

data class DriveReceiptSource(
    val imageHash: String?,
    val status: String,
    val extractedData: String,
    val transactionId: UUID?,
    val transactionOccurredAt: Instant?,
    val createdAt: Instant,
    val driveFileId: String?
)

/**
 * Saves a receipt photo to Duit/Receipts/<year>/<month> in the user's Drive.
 * Duit never stores the photo: the app sends it again after the scan, and it must be the very image Duit read.
 */
@Service
class DriveReceiptService(
    private val connections: DriveConnectionRepository,
    private val encryption: GmailTokenEncryptionService,
    private val drive: GoogleDriveClient,
    private val receipts: ReceiptService,
    private val transactions: TransactionService,
    private val objectMapper: ObjectMapper,
    private val consents: ConsentService
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun status(userId: UUID): Mono<DriveStatusResponse> =
        // Off without permission too, so accounts connected before permissions existed send nothing until they are asked.
        connections.encryptedToken(userId).filterWhen { consents.isGranted(userId, ConsentPurpose.drive_storage) }
            .map { DriveStatusResponse(true) }.defaultIfEmpty(DriveStatusResponse(false))

    /** Forgets the token first, so Drive is off even if Google's revoke call fails. */
    fun disconnect(userId: UUID): Mono<Void> =
        consents.withdraw(userId, ConsentPurpose.drive_storage).then(connections.encryptedToken(userId)).flatMap { encrypted ->
            connections.delete(userId, encrypted).then(
                Mono.fromCallable { encryption.decrypt(encrypted) }.flatMap(drive::revoke)
                    .onErrorResume { failure -> logger.warn("Drive revoke did not complete: {}", failure.javaClass.simpleName); Mono.empty() }
            )
        }.then()

    suspend fun save(userId: UUID, extractionId: UUID, bytes: ByteArray, contentType: String): DriveReceiptResponse {
        receipts.validateReceiptImage(bytes, contentType)
        val receipt = connections.receipt(extractionId, userId).awaitSingleOrNull()
            ?.takeIf { it.status != "discarded" }
            ?: throw ReceiptProcessingException("Receipt not found", "Receipt not found")
        if (receipt.imageHash == null || receipt.imageHash != sha256(bytes)) {
            throw ReceiptProcessingException("Photo does not match the scanned receipt", "This photo isn't the receipt Duit read.")
        }
        receipt.driveFileId?.let { return DriveReceiptResponse("saved", it) }

        if (!status(userId).awaitSingle().connected) return DriveReceiptResponse("not_connected")
        val encrypted = connections.encryptedToken(userId).awaitSingleOrNull() ?: return DriveReceiptResponse("not_connected")
        val accessToken = try {
            drive.refresh(encryption.decrypt(encrypted)).awaitSingle()
        } catch (_: DriveReconnectException) {
            connections.delete(userId, encrypted).awaitSingle()
            return DriveReceiptResponse("reconnect")
        } catch (_: GmailConnectionException) {
            // Usually a wrong encryption key on the server, so the connection is kept for when it is fixed.
            throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        }

        val (day, name) = describe(userId, receipt)
        val folder = drive.folderPath(accessToken, listOf(DriveExportService.DUIT_FOLDER, "Receipts", "${day.year}", "%02d".format(day.monthValue))).awaitSingle()
        val fileId = drive.uploadFile(accessToken, "$name.${extension(contentType)}", contentType.substringBefore(';').trim(), bytes, folder).awaitSingle()
        return DriveReceiptResponse("saved", connections.markSaved(extractionId, userId, fileId).awaitSingle())
    }

    /** The day it was paid, and a file name like "2026-12-18 · Ikan Bakar Pak Din · RM84.10". Prefers what the user confirmed. */
    private suspend fun describe(userId: UUID, receipt: DriveReceiptSource): Pair<LocalDate, String> {
        val confirmed = if (receipt.transactionId != null && receipt.transactionOccurredAt != null) {
            try {
                transactions.getTransactionForSourceReference(userId, receipt.transactionId, receipt.transactionOccurredAt)
            } catch (_: TransactionNotFoundException) {
                null
            }
        } else null
        val read = objectMapper.readValue(receipt.extractedData, ExtractedReceiptData::class.java)
        val day = confirmed?.occurredAt?.atZone(DriveExportService.ZONE)?.toLocalDate()
            ?: read.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: receipt.createdAt.atZone(DriveExportService.ZONE).toLocalDate()
        val merchant = (confirmed?.merchantName ?: read.merchantName)
            ?.replace(UNSAFE_NAME, " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(80)
            ?.takeIf(String::isNotBlank) ?: "Receipt"
        val currency = confirmed?.currency ?: read.currency
        val amount = (confirmed?.amount?.toBigDecimal() ?: read.total).setScale(2, RoundingMode.HALF_UP)
        return day to "$day · $merchant · ${money(currency, amount)}"
    }

    companion object {
        // Slashes and control characters would read as paths or break the name in Drive.
        private val UNSAFE_NAME = Regex("[\\p{Cntrl}/\\\\]")

        fun money(currency: String, amount: BigDecimal) =
            if (currency == "MYR") "RM${amount.toPlainString()}" else "$currency ${amount.toPlainString()}"

        fun extension(contentType: String) = when (contentType.substringBefore(';').trim().lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

@RestController
@RequestMapping("/drive")
class DriveReceiptController(
    private val exports: DriveExportService,
    private val service: DriveReceiptService,
    private val uploadReader: ReceiptUploadReader,
    private val rateLimits: RateLimitCoordinator
) {
    @GetMapping("/status")
    @Operation(operationId = "driveStatus", summary = "Whether receipt photos are saved to Google Drive")
    fun status(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<DriveStatusResponse>> =
        service.status(userId).map { it.toApiResponse(exchange) }

    @PostMapping("/connect")
    @Operation(operationId = "connectDrive", summary = "Connect Google Drive for receipt photos", description = "Returns the Google URL where the user allows Duit to keep saving files it creates.")
    fun connect(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<DriveExportStartResponse>> =
        exports.connect(userId).map { it.toApiResponse(exchange) }

    @DeleteMapping("/disconnect")
    @Operation(operationId = "disconnectDrive", summary = "Stop saving receipt photos to Google Drive", description = "Forgets and revokes Duit's Drive access. Files already in Drive stay there.")
    fun disconnect(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<DriveStatusResponse>> =
        service.disconnect(userId).thenReturn(DriveStatusResponse(false).toApiResponse(exchange))

    @PostMapping("/receipts/{extractionId}", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @Operation(
        operationId = "saveReceiptToDrive",
        summary = "Save a scanned receipt's photo to Google Drive",
        description = "Send the same photo that was scanned. Duit checks it matches, uploads it once, and does not keep it.",
        requestBody = OpenApiRequestBody(
            required = true,
            content = [Content(mediaType = MediaType.MULTIPART_FORM_DATA_VALUE, schema = Schema(implementation = com.duit.receipt.ReceiptUploadRequest::class))]
        )
    )
    suspend fun saveReceipt(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable extractionId: UUID,
        @RequestPart("file") file: FilePart,
        exchange: ServerWebExchange
    ): ApiResponse<DriveReceiptResponse> =
        // A photo is held in memory twice while it uploads, so only a few may run at once.
        rateLimits.protectSuspend(RateLimitPolicyNames.DRIVE_RECEIPT, RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())) {
            val upload = uploadReader.read(file)
            service.save(userId, extractionId, upload.bytes, upload.contentType)
        }.toApiResponse(exchange)
}
