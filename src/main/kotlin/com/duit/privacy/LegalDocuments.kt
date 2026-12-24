package com.duit.privacy

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import io.r2dbc.spi.Row
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.mono
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Instant
import java.util.UUID

enum class LegalDocumentType(val acceptance: String) { terms("accepted"), privacy("acknowledged") }

enum class LegalLanguage { en, ms }

/** The version the user confirmed. The server decides which version is current and when it was confirmed. */
interface LegalConfirmation {
    val acceptedTermsVersion: String?
    val acknowledgedPrivacyVersion: String?
    val legalLanguage: LegalLanguage
}

data class LegalAcceptanceRequest(
    @field:NotBlank(message = "Agree to the Terms and Conditions to continue")
    @field:Size(max = 16)
    @get:Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    override val acceptedTermsVersion: String?,

    @field:NotBlank(message = "Confirm that you have read the Privacy Notice to continue")
    @field:Size(max = 16)
    @get:Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    override val acknowledgedPrivacyVersion: String?,

    override val legalLanguage: LegalLanguage = LegalLanguage.en
) : LegalConfirmation

data class LegalDocumentResponse(
    val type: LegalDocumentType,
    val version: String,
    val language: LegalLanguage,
    val effectiveAt: Instant,
    @get:Schema(description = "SHA-256 of content, as recorded when this version was published.")
    val contentHash: String,
    @get:Schema(description = "Plain text: '# ' title, '## ' numbered headings, '- ' list items, blank lines between paragraphs.")
    val content: String,
    @get:Schema(description = "Who runs this copy of Duit. Null until the operator sets it.")
    val operatorName: String?,
    val contactEmail: String?
)

data class LegalDocumentStatus(
    val currentVersion: String,
    val confirmedVersion: String?,
    val confirmedAt: Instant?,
    val actionRequired: Boolean
)

data class LegalStatusResponse(val terms: LegalDocumentStatus, val privacy: LegalDocumentStatus) {
    val actionRequired: Boolean get() = terms.actionRequired || privacy.actionRequired
}

/** The user confirmed a version that is no longer, or never was, the current one. */
class LegalVersionOutdatedException : RuntimeException("Legal document version is not current")

class LegalAcceptanceRequiredException : RuntimeException("Current legal documents have not been confirmed")

private data class PublishedDocument(
    val id: UUID,
    val type: LegalDocumentType,
    val version: String,
    val language: LegalLanguage,
    val contentHash: String,
    val effectiveAt: Instant
)

@Service
class LegalDocumentService(
    private val db: DatabaseClient,
    private val transactions: TransactionalOperator,
    @Value("\${app.legal.operator-name:}") private val operatorName: String,
    @Value("\${app.legal.contact-email:}") private val contactEmail: String
) {
    fun document(type: LegalDocumentType, language: LegalLanguage): Mono<LegalDocumentResponse> =
        current(type, language).flatMap { published ->
            Mono.fromCallable { ClassPathResource(resourceName(published.type, published.version, published.language)).contentAsByteArray }
                .subscribeOn(Schedulers.boundedElastic())
                .map { bytes ->
                    // Someone edited a published version. Showing it would put words in front of users that nobody accepted.
                    check(DriveReceiptService.sha256(bytes) == published.contentHash) {
                        "Published ${published.type} ${published.version} (${published.language}) was changed; publish a new version instead"
                    }
                    LegalDocumentResponse(
                        published.type, published.version, published.language, published.effectiveAt, published.contentHash,
                        bytes.toString(Charsets.UTF_8), operatorName.ifBlank { null }, contactEmail.ifBlank { null }
                    )
                }
        }

    fun status(userId: UUID): Mono<LegalStatusResponse> =
        Mono.zip(status(userId, LegalDocumentType.terms), status(userId, LegalDocumentType.privacy))
            .map { LegalStatusResponse(it.t1, it.t2) }

    /** The Privacy Notice version in force, once the user has confirmed both current documents. */
    fun requireConfirmed(userId: UUID): Mono<String> = status(userId).map {
        if (it.actionRequired) throw LegalAcceptanceRequiredException()
        it.privacy.currentVersion
    }

    /** Records both confirmations or neither. Joins the caller's transaction, so sign-up is all or nothing. */
    suspend fun confirm(userId: UUID, confirmation: LegalConfirmation) {
        val terms = requireCurrent(LegalDocumentType.terms, confirmation.acceptedTermsVersion, confirmation.legalLanguage)
        val privacy = requireCurrent(LegalDocumentType.privacy, confirmation.acknowledgedPrivacyVersion, confirmation.legalLanguage)
        transactions.transactional(record(userId, terms).then(record(userId, privacy)).thenReturn(true)).awaitSingle()
    }

    private suspend fun requireCurrent(type: LegalDocumentType, version: String?, language: LegalLanguage): PublishedDocument =
        current(type, language).awaitSingle().also { if (it.version != version) throw LegalVersionOutdatedException() }

    private fun record(userId: UUID, document: PublishedDocument): Mono<Long> =
        db.sql(
            """
            INSERT INTO user_legal_acceptances (user_id, document_id, acceptance_type) VALUES (:userId, :documentId, :type)
            ON CONFLICT (user_id, document_id) DO NOTHING
            """.trimIndent()
        ).bind("userId", userId).bind("documentId", document.id).bind("type", document.type.acceptance).fetch().rowsUpdated()

    private fun status(userId: UUID, type: LegalDocumentType): Mono<LegalDocumentStatus> =
        current(type, LegalLanguage.en).flatMap { current ->
            db.sql(
                """
                SELECT d.version, a.accepted_at FROM user_legal_acceptances a JOIN legal_documents d ON d.id = a.document_id
                WHERE a.user_id = :userId AND d.document_type = :type
                ORDER BY d.effective_at DESC, a.accepted_at LIMIT 1
                """.trimIndent()
            ).bind("userId", userId).bind("type", type.name)
                .map { row, _ ->
                    val version = requireNotNull(row.get("version", String::class.java))
                    LegalDocumentStatus(current.version, version, row.get("accepted_at", Instant::class.java), version != current.version)
                }
                .one()
                .defaultIfEmpty(LegalDocumentStatus(current.version, null, null, true))
        }

    private fun current(type: LegalDocumentType, language: LegalLanguage): Mono<PublishedDocument> =
        db.sql(
            """
            SELECT id, document_type, version, language, content_hash, effective_at FROM legal_documents
            WHERE document_type = :type AND language = :language AND effective_at <= NOW()
            ORDER BY effective_at DESC, published_at DESC LIMIT 1
            """.trimIndent()
        ).bind("type", type.name).bind("language", language.name).map { row, _ -> published(row) }.one()
            .switchIfEmpty(Mono.error(IllegalStateException("No published $type document in $language")))

    private fun published(row: Row) = PublishedDocument(
        requireNotNull(row.get("id", UUID::class.java)),
        LegalDocumentType.valueOf(requireNotNull(row.get("document_type", String::class.java))),
        requireNotNull(row.get("version", String::class.java)),
        LegalLanguage.valueOf(requireNotNull(row.get("language", String::class.java))),
        requireNotNull(row.get("content_hash", String::class.java)),
        requireNotNull(row.get("effective_at", Instant::class.java))
    )

    companion object {
        fun resourceName(type: LegalDocumentType, version: String, language: LegalLanguage) = "legal/$type-$version.$language.md"
    }
}

@RestController
@RequestMapping("/legal")
class LegalController(private val legal: LegalDocumentService) {
    @GetMapping("/documents/{type}")
    @SecurityRequirements
    @Operation(operationId = "getLegalDocument", summary = "Read the current Terms or Privacy Notice", description = "Public. No account needed.")
    fun document(
        @PathVariable type: LegalDocumentType,
        @RequestParam(defaultValue = "en") language: LegalLanguage,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<LegalDocumentResponse>> = legal.document(type, language).map { it.toApiResponse(exchange) }

    @GetMapping("/status")
    @Operation(operationId = "getLegalStatus", summary = "Which legal documents the user has confirmed")
    fun status(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<LegalStatusResponse>> =
        legal.status(userId).map { it.toApiResponse(exchange) }

    @PostMapping("/acceptances")
    @Operation(
        operationId = "confirmLegalDocuments",
        summary = "Agree to the current Terms and acknowledge the current Privacy Notice",
        description = "For accounts made before these versions. Repeating it changes nothing. 409 when a version is not current."
    )
    fun confirm(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: LegalAcceptanceRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<LegalStatusResponse>> =
        mono { legal.confirm(userId, request) }.then(legal.status(userId)).map { it.toApiResponse(exchange) }
}
