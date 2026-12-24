package com.duit.privacy

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.gmail.GmailConnectionService
import com.duit.gmail.GmailDisconnectRequest
import io.swagger.v3.oas.annotations.Operation
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

/** Each optional use of an outside service has its own permission. */
enum class ConsentPurpose { receipt_scan, statement_import, gmail_import, weekly_insight, drive_storage }

class ConsentRequiredException(val purpose: ConsentPurpose) : RuntimeException("Permission is required for $purpose")

data class ConsentRequest(val granted: Boolean)

data class ConsentResponse(
    val purpose: ConsentPurpose,
    val granted: Boolean,
    val changedAt: Instant? = null,
    val policyVersion: String? = null
)

enum class PrivacyActivityType { terms_accepted, privacy_acknowledged, consent_granted, consent_withdrawn }

data class PrivacyActivityResponse(
    val type: PrivacyActivityType,
    val purpose: ConsentPurpose?,
    val version: String,
    val recordedAt: Instant
)

@Service
class ConsentService(
    private val db: DatabaseClient,
    private val legal: LegalDocumentService,
    private val deletionGuard: DeletionGuard,
    private val transactions: TransactionalOperator
) {
    fun list(userId: UUID): Mono<List<ConsentResponse>> =
        db.sql(
            """
            SELECT DISTINCT ON (processing_purpose) processing_purpose, action, policy_version, recorded_at
            FROM user_consent_events WHERE user_id = :userId ORDER BY processing_purpose, id DESC
            """.trimIndent()
        ).bind("userId", userId)
            .map { row, _ ->
                ConsentResponse(
                    ConsentPurpose.valueOf(requireNotNull(row.get("processing_purpose", String::class.java))),
                    row.get("action", String::class.java) == GRANTED,
                    row.get("recorded_at", Instant::class.java),
                    row.get("policy_version", String::class.java)
                )
            }
            .all().collectMap(ConsentResponse::purpose)
            .map { answered -> ConsentPurpose.entries.map { answered[it] ?: ConsentResponse(it, granted = false) } }

    fun isGranted(userId: UUID, purpose: ConsentPurpose): Mono<Boolean> =
        list(userId).map { answers -> answers.single { it.purpose == purpose }.granted }

    /** Call right before anything leaves Duit for [purpose]. Always reads the database, so a withdrawal counts at once. */
    fun require(userId: UUID, purpose: ConsentPurpose): Mono<Void> =
        isGranted(userId, purpose).flatMap { if (it) Mono.empty() else Mono.error(ConsentRequiredException(purpose)) }

    fun grant(userId: UUID, purpose: ConsentPurpose): Mono<Void> =
        legal.requireConfirmed(userId).flatMap { record(userId, purpose, GRANTED, it) }

    /** Works even when the user has not confirmed the newest documents: stopping must never be blocked. */
    fun withdraw(userId: UUID, purpose: ConsentPurpose): Mono<Void> =
        legal.status(userId).flatMap { record(userId, purpose, WITHDRAWN, it.privacy.currentVersion) }

    /** Adds a row only when the answer changes, so a double tap or a repeated request leaves one record. */
    private fun record(userId: UUID, purpose: ConsentPurpose, action: String, version: String): Mono<Void> {
        // Locks this user's row so two requests at once cannot both see the old answer.
        val lock = db.sql("SELECT id FROM users WHERE id = :userId FOR NO KEY UPDATE").bind("userId", userId).fetch().one()
        val insert = db.sql(
            """
            INSERT INTO user_consent_events (user_id, processing_purpose, action, policy_version)
            SELECT :userId, :purpose, :action, :version
            WHERE :action <> COALESCE((
                SELECT action FROM user_consent_events
                WHERE user_id = :userId AND processing_purpose = :purpose ORDER BY id DESC LIMIT 1
            ), '$WITHDRAWN')
            """.trimIndent()
        ).bind("userId", userId).bind("purpose", purpose.name).bind("action", action).bind("version", version).fetch().rowsUpdated()
        return deletionGuard.ensureActive(userId).then(transactions.transactional(lock.then(insert))).then()
    }

    fun activity(userId: UUID): Flux<PrivacyActivityResponse> =
        db.sql(
            """
            SELECT 'consent_' || action AS type, processing_purpose, policy_version AS version, recorded_at, id AS position
            FROM user_consent_events WHERE user_id = :userId
            UNION ALL
            SELECT d.document_type || '_' || a.acceptance_type, NULL, d.version, a.accepted_at, 0
            FROM user_legal_acceptances a JOIN legal_documents d ON d.id = a.document_id WHERE a.user_id = :userId
            ORDER BY recorded_at DESC, position DESC
            """.trimIndent()
        ).bind("userId", userId)
            .map { row, _ ->
                PrivacyActivityResponse(
                    PrivacyActivityType.valueOf(requireNotNull(row.get("type", String::class.java))),
                    row.get("processing_purpose", String::class.java)?.let(ConsentPurpose::valueOf),
                    requireNotNull(row.get("version", String::class.java)),
                    requireNotNull(row.get("recorded_at", Instant::class.java))
                )
            }
            .all()

    private companion object {
        const val GRANTED = "granted"
        const val WITHDRAWN = "withdrawn"
    }
}

@RestController
@RequestMapping("/privacy")
class ConsentController(
    private val consents: ConsentService,
    private val gmail: GmailConnectionService,
    private val drive: DriveReceiptService
) {
    @GetMapping("/consents")
    @Operation(operationId = "listConsents", summary = "The user's permissions for optional processing")
    fun list(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<List<ConsentResponse>>> =
        consents.list(userId).map { it.toApiResponse(exchange) }

    @PutMapping("/consents/{purpose}")
    @Operation(
        operationId = "setConsent",
        summary = "Give or withdraw one permission",
        description = "Withdrawing gmail_import or drive_storage also disconnects that service. Records already in Duit are kept."
    )
    fun set(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable purpose: ConsentPurpose,
        @RequestBody request: ConsentRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<List<ConsentResponse>>> {
        val change = when {
            request.granted -> consents.grant(userId, purpose)
            // Both record the withdrawal before they drop Google's token.
            purpose == ConsentPurpose.gmail_import -> gmail.disconnect(userId, GmailDisconnectRequest()).then()
            purpose == ConsentPurpose.drive_storage -> drive.disconnect(userId)
            else -> consents.withdraw(userId, purpose)
        }
        return change.then(consents.list(userId)).map { it.toApiResponse(exchange) }
    }

    @GetMapping("/activity")
    @Operation(operationId = "listPrivacyActivity", summary = "What the user has agreed to, allowed and withdrawn, newest first")
    fun activity(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): Mono<ApiResponse<List<PrivacyActivityResponse>>> =
        consents.activity(userId).collectList().map { it.toApiResponse(exchange) }
}
