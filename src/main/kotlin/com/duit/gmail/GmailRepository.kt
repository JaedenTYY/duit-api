package com.duit.gmail

import io.r2dbc.spi.Row
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Repository
class GmailRepository(
    private val databaseClient: DatabaseClient
) {
    fun findScheduledSyncUsers(): Flux<UUID> =
        databaseClient.sql(
            """
            SELECT user_id FROM gmail_connections
            WHERE status = 'connected' AND encrypted_refresh_token IS NOT NULL
            ORDER BY user_id
            """.trimIndent()
        )
            .map { row, _ -> requireNotNull(row.get("user_id", UUID::class.java)) }
            .all()

    fun findConnection(userId: UUID): Mono<GmailConnection> =
        databaseClient.sql(
            """
            SELECT id, user_id, provider_email, encrypted_refresh_token, scopes,
                   status, connected_at, disconnected_at
            FROM gmail_connections
            WHERE user_id = :userId
            """.trimIndent()
        )
            .bind("userId", userId)
            .map { row, _ -> mapConnection(row) }
            .one()

    fun findConnectionForUpdate(userId: UUID): Mono<GmailConnection> =
        databaseClient.sql(
            """
            SELECT id, user_id, provider_email, encrypted_refresh_token, scopes,
                   status, connected_at, disconnected_at
            FROM gmail_connections
            WHERE user_id = :userId
            FOR UPDATE
            """.trimIndent()
        )
            .bind("userId", userId)
            .map { row, _ -> mapConnection(row) }
            .one()

    fun saveConnection(
        userId: UUID,
        providerEmail: String,
        encryptedRefreshToken: String?,
        scopes: String
    ): Mono<GmailConnection> {
        var spec = databaseClient.sql(
            """
            INSERT INTO gmail_connections (
                user_id, provider_email, encrypted_refresh_token, scopes
            )
            VALUES (:userId, :providerEmail, :encryptedToken, :scopes)
            ON CONFLICT (user_id)
            DO UPDATE SET
                provider_email = EXCLUDED.provider_email,
                encrypted_refresh_token = EXCLUDED.encrypted_refresh_token,
                scopes = EXCLUDED.scopes,
                status = 'connected',
                connected_at = NOW(),
                disconnected_at = NULL,
                updated_at = NOW()
            RETURNING id, user_id, provider_email, encrypted_refresh_token, scopes,
                      status, connected_at, disconnected_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("providerEmail", providerEmail)
            .bind("scopes", scopes)
        spec = encryptedRefreshToken?.let { spec.bind("encryptedToken", it) }
            ?: spec.bindNull("encryptedToken", String::class.java)
        return spec.map { row, _ -> mapConnection(row) }.one()
    }

    fun disconnect(userId: UUID): Mono<Void> =
        databaseClient.sql(
            """
            UPDATE gmail_connections
            SET status = 'disconnected',
                encrypted_refresh_token = NULL,
                disconnected_at = NOW(),
                updated_at = NOW()
            WHERE user_id = :userId
            """.trimIndent()
        )
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .then()

    /** Still "connected", but without a token: the app then asks to reconnect. A newer connection is left alone. */
    fun forgetEndedToken(userId: UUID, encryptedRefreshToken: String): Mono<Long> =
        databaseClient.sql(
            """
            UPDATE gmail_connections
            SET encrypted_refresh_token = NULL, updated_at = NOW()
            WHERE user_id = :userId AND encrypted_refresh_token = :encryptedToken
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("encryptedToken", encryptedRefreshToken)
            .fetch()
            .rowsUpdated()

    fun deleteExtractions(userId: UUID): Mono<Long> =
        databaseClient.sql(
            """
            DELETE FROM email_extractions
            WHERE user_id = :userId
            """.trimIndent()
        )
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()

    fun messageExists(userId: UUID, gmailMessageId: String): Mono<Boolean> =
        databaseClient.sql(
            """
            SELECT EXISTS(
                SELECT 1 FROM email_extractions
                WHERE user_id = :userId AND gmail_message_id = :messageId
                UNION ALL
                SELECT 1 FROM gmail_source_tombstones
                WHERE user_id = :userId AND gmail_message_id = :messageId
            ) AS present
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("messageId", gmailMessageId)
            .map { row, _ ->
                row.get("present", java.lang.Boolean::class.java)?.booleanValue() ?: false
            }
            .one()

    fun insertExtraction(
        userId: UUID,
        message: GmailMessage,
        parsed: ParsedEmailReceipt,
        suggestedCategoryId: UUID?,
        confidence: String?
    ): Mono<Boolean> {
        var spec = databaseClient.sql(
            """
            INSERT INTO email_extractions (
                user_id, gmail_message_id, sender, subject, received_at,
                merchant_name, amount, currency, occurred_at,
                suggested_category_id, categorisation_confidence
            )
            SELECT
                :userId, :messageId, :sender, :subject, :receivedAt,
                :merchantName, :amount, :currency, :occurredAt,
                :categoryId, :confidence
            WHERE NOT EXISTS (
                SELECT 1
                FROM gmail_source_tombstones
                WHERE user_id = :userId AND gmail_message_id = :messageId
            )
            ON CONFLICT (user_id, gmail_message_id) DO NOTHING
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("messageId", message.messageId)
            .bind("sender", message.sender.take(320))
            .bind("subject", message.subject.take(500))
            .bind("receivedAt", message.receivedAt)
            .bind("merchantName", parsed.merchantName)
            .bind("amount", parsed.amount)
            .bind("currency", parsed.currency)
            .bind("occurredAt", parsed.occurredAt)
        spec = suggestedCategoryId?.let { spec.bind("categoryId", it) }
            ?: spec.bindNull("categoryId", UUID::class.java)
        spec = confidence?.let { spec.bind("confidence", it) }
            ?: spec.bindNull("confidence", String::class.java)
        return spec.fetch().rowsUpdated().map { it == 1L }
    }

    fun findExtractions(
        userId: UUID,
        status: EmailExtractionStatus
    ): Flux<EmailExtraction> =
        databaseClient.sql(
            """
            SELECT ee.id, ee.user_id, ee.gmail_message_id, ee.sender, ee.subject,
                   ee.received_at, ee.merchant_name, ee.amount, ee.currency,
                   ee.occurred_at, ee.suggested_category_id,
                   c.name AS suggested_category_name, ee.categorisation_confidence,
                   ee.status, ee.transaction_id, ee.transaction_occurred_at, ee.created_at,
                   dup.id AS dup_id, dup.merchant AS dup_merchant, dup.amount AS dup_amount,
                   dup.currency AS dup_currency, dup.occurred_at AS dup_occurred_at, dup.source AS dup_source
            FROM email_extractions ee
            LEFT JOIN categories c ON c.id = ee.suggested_category_id
            -- Same purchase already recorded from another source (a receipt photo, a statement row, another
            -- email for the same order)? Exact amount and currency within two days either side; the closest wins.
            -- Bounding occurred_at keeps the lookup on the matching hypertable chunks.
            -- shortcut: exact amount in the same currency only, so a foreign purchase billed in MYR on a statement
            -- is not matched; add merchant similarity and FX tolerance with the Phase B cross-source matcher.
            LEFT JOIN LATERAL (
                SELECT t.id, COALESCE(m.name, t.description) AS merchant, t.amount, t.currency,
                       t.occurred_at, t.source
                FROM transactions t
                LEFT JOIN merchants m ON m.id = t.merchant_id
                WHERE ee.status = 'pending'
                  AND t.user_id = ee.user_id
                  AND t.currency = ee.currency
                  AND t.amount = ee.amount
                  AND t.occurred_at BETWEEN ee.occurred_at - INTERVAL '2 days'
                                        AND ee.occurred_at + INTERVAL '2 days'
                ORDER BY ABS(EXTRACT(EPOCH FROM t.occurred_at - ee.occurred_at)), t.id
                LIMIT 1
            ) dup ON TRUE
            WHERE ee.user_id = :userId AND ee.status = :status
            ORDER BY ee.received_at DESC
            LIMIT 100
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("status", status.name)
            .map { row, _ -> mapExtraction(row).copy(possibleDuplicate = mapPossibleDuplicate(row)) }
            .all()

    fun findExtractionForUpdate(userId: UUID, extractionId: UUID): Mono<EmailExtraction> =
        databaseClient.sql(
            """
            SELECT ee.id, ee.user_id, ee.gmail_message_id, ee.sender, ee.subject,
                   ee.received_at, ee.merchant_name, ee.amount, ee.currency,
                   ee.occurred_at, ee.suggested_category_id,
                   c.name AS suggested_category_name, ee.categorisation_confidence,
                   ee.status, ee.transaction_id, ee.transaction_occurred_at, ee.created_at
            FROM email_extractions ee
            LEFT JOIN categories c ON c.id = ee.suggested_category_id
            WHERE ee.user_id = :userId AND ee.id = :extractionId
            FOR UPDATE OF ee
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("extractionId", extractionId)
            .map { row, _ -> mapExtraction(row) }
            .one()

    fun markConfirmed(
        userId: UUID,
        extractionId: UUID,
        transactionId: UUID,
        transactionOccurredAt: Instant
    ): Mono<Void> =
        databaseClient.sql(
            """
            UPDATE email_extractions
            SET status = 'confirmed',
                transaction_id = :transactionId,
                transaction_occurred_at = :transactionOccurredAt
            WHERE id = :extractionId AND user_id = :userId AND status = 'pending'
            """.trimIndent()
        )
            .bind("transactionId", transactionId)
            .bind("transactionOccurredAt", transactionOccurredAt)
            .bind("extractionId", extractionId)
            .bind("userId", userId)
            .fetch()
            .rowsUpdated()
            .flatMap { updated ->
                if (updated == 1L) Mono.empty()
                else Mono.error(GmailExtractionConflictException("Email extraction is no longer pending"))
            }

    fun markSkipped(userId: UUID, extractionId: UUID): Mono<EmailExtraction> =
        databaseClient.sql(
            """
            UPDATE email_extractions
            SET status = 'skipped'
            WHERE id = :extractionId AND user_id = :userId AND status = 'pending'
            RETURNING id, user_id, gmail_message_id, sender, subject, received_at,
                      merchant_name, amount, currency, occurred_at, suggested_category_id,
                      NULL::TEXT AS suggested_category_name, categorisation_confidence,
                      status, transaction_id, transaction_occurred_at, created_at
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("extractionId", extractionId)
            .map { row, _ -> mapExtraction(row) }
            .one()

    fun tombstoneExtractions(userId: UUID): Mono<Long> = databaseClient.sql(
        """
        INSERT INTO gmail_source_tombstones (user_id, gmail_message_id, reason)
        SELECT user_id, gmail_message_id, 'disconnect_delete'
        FROM email_extractions
        WHERE user_id = :userId
        ON CONFLICT (user_id, gmail_message_id) DO NOTHING
        """.trimIndent()
    )
        .bind("userId", userId)
        .fetch()
        .rowsUpdated()

    private fun mapConnection(row: Row) = GmailConnection(
        id = requireNotNull(row.get("id", UUID::class.java)),
        userId = requireNotNull(row.get("user_id", UUID::class.java)),
        providerEmail = requireNotNull(row.get("provider_email", String::class.java)),
        encryptedRefreshToken = row.get("encrypted_refresh_token", String::class.java),
        scopes = requireNotNull(row.get("scopes", String::class.java)),
        status = GmailConnectionStatus.valueOf(requireNotNull(row.get("status", String::class.java))),
        connectedAt = requireNotNull(row.get("connected_at", Instant::class.java)),
        disconnectedAt = row.get("disconnected_at", Instant::class.java)
    )

    private fun mapExtraction(row: Row) = EmailExtraction(
        id = requireNotNull(row.get("id", UUID::class.java)),
        userId = requireNotNull(row.get("user_id", UUID::class.java)),
        gmailMessageId = requireNotNull(row.get("gmail_message_id", String::class.java)),
        sender = requireNotNull(row.get("sender", String::class.java)),
        subject = requireNotNull(row.get("subject", String::class.java)),
        receivedAt = requireNotNull(row.get("received_at", Instant::class.java)),
        merchantName = requireNotNull(row.get("merchant_name", String::class.java)),
        amount = requireNotNull(row.get("amount", BigDecimal::class.java)),
        currency = requireNotNull(row.get("currency", String::class.java)),
        occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java)),
        suggestedCategoryId = row.get("suggested_category_id", UUID::class.java),
        suggestedCategoryName = row.get("suggested_category_name", String::class.java),
        categorisationConfidence = row.get("categorisation_confidence", String::class.java),
        status = EmailExtractionStatus.valueOf(requireNotNull(row.get("status", String::class.java))),
        transactionId = row.get("transaction_id", UUID::class.java),
        transactionOccurredAt = row.get("transaction_occurred_at", Instant::class.java),
        createdAt = requireNotNull(row.get("created_at", Instant::class.java))
    )

    private fun mapPossibleDuplicate(row: Row) = row.get("dup_id", UUID::class.java)?.let { id ->
        PossibleDuplicate(
            transactionId = id,
            merchantName = row.get("dup_merchant", String::class.java),
            amount = requireNotNull(row.get("dup_amount", BigDecimal::class.java)),
            currency = requireNotNull(row.get("dup_currency", String::class.java)),
            occurredAt = requireNotNull(row.get("dup_occurred_at", Instant::class.java)),
            source = requireNotNull(row.get("dup_source", String::class.java))
        )
    }
}
