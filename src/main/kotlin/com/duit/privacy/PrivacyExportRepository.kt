package com.duit.privacy

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

data class ExportProfile(
    val id: UUID,
    val email: String,
    val fullName: String,
    val preferredCurrency: String,
    val isActive: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class ExportTransaction(
    val amount: BigDecimal,
    val currency: String,
    val amountMyr: BigDecimal,
    val fxRate: BigDecimal,
    val merchant: String?,
    val category: String?,
    val description: String?,
    val source: String,
    val occurredAt: Instant,
    val createdAt: Instant
)

data class ExportReceipt(
    val id: UUID,
    val status: String,
    val confidence: String,
    val extractedData: JsonNode,
    val rawOcrText: String,
    val createdAt: Instant,
    val items: JsonNode
)

data class ExportStatement(
    val id: UUID,
    val fileName: String,
    val status: String,
    val createdAt: Instant,
    val confirmedAt: Instant?,
    val rows: JsonNode
)

data class ExportGmailConnection(
    val providerEmail: String,
    val scopes: String,
    val status: String,
    val connectedAt: Instant,
    val disconnectedAt: Instant?,
    val updatedAt: Instant
)

data class ExportEmailExtraction(
    val id: UUID,
    val sender: String,
    val subject: String,
    val receivedAt: Instant,
    val merchantName: String,
    val amount: BigDecimal,
    val currency: String,
    val occurredAt: Instant,
    val suggestedCategory: String?,
    val categorisationConfidence: String?,
    val status: String,
    val createdAt: Instant
)

data class ExportBill(
    val id: UUID,
    val merchantName: String?,
    val status: String,
    val currency: String,
    val subtotal: BigDecimal,
    val taxAmount: BigDecimal,
    val serviceCharge: BigDecimal,
    val totalAmount: BigDecimal,
    val expiresAt: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
    val items: JsonNode,
    val participants: JsonNode,
    val claims: JsonNode
)

data class ExportInsight(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val content: JsonNode,
    val generatedAt: Instant
)

data class ExportAnomaly(
    val algorithm: String,
    val modelVersion: Int,
    val anomalyScore: BigDecimal,
    val threshold: BigDecimal,
    val coldStart: Boolean,
    val anomaly: Boolean,
    val title: String,
    val explanation: String,
    val processedAt: Instant,
    val alertStatus: String?
)

data class ExportAnomalyAlert(
    val anomalyScore: BigDecimal,
    val threshold: BigDecimal,
    val status: String,
    val createdAt: Instant
)

data class ExportMerchantPreference(
    val merchant: String,
    val category: String,
    val source: String,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class ExportPaymentQrProfile(
    val id: UUID,
    val provider: String,
    val displayName: String,
    val qrImageUrl: String?,
    val qrPayload: String?,
    val isDefault: Boolean,
    val createdAt: Instant
)

@Repository
class PrivacyExportRepository(
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper,
    private val properties: PrivacyProperties
) {
    fun profile(userId: UUID): Mono<ExportProfile> = databaseClient.sql(
        """
        SELECT id, email, full_name, preferred_currency, is_active, created_at, updated_at
        FROM users WHERE id = :userId
        """.trimIndent()
    ).bind("userId", userId).map { row, _ ->
        ExportProfile(
            uuid(row, "id"), text(row, "email"), text(row, "full_name"),
            text(row, "preferred_currency"), bool(row, "is_active"),
            instant(row, "created_at"), instant(row, "updated_at")
        )
    }.one()

    fun transactions(userId: UUID): Flux<ExportTransaction> =
        transactionPage(userId, null)
            .expand { page ->
                if (page.size < properties.exportPageSize) Mono.empty()
                else transactionPage(userId, page.last())
            }
            .concatMapIterable { it }
            .map { it.value }

    private fun transactionPage(
        userId: UUID,
        cursor: ExportTransactionCursor?
    ): Mono<List<ExportTransactionCursor>> {
        val cursorClause = if (cursor == null) "" else
            "AND (t.occurred_at, t.id) > (:cursorTime, :cursorId)"
        var spec = databaseClient.sql(
            """
            SELECT t.id, t.amount, t.currency, t.amount_myr, t.fx_rate, m.name AS merchant,
                   c.name AS category, t.description, t.source, t.occurred_at, t.created_at
            FROM transactions t
            LEFT JOIN merchants m ON m.id = t.merchant_id
            LEFT JOIN categories c ON c.id = t.category_id
            WHERE t.user_id = :userId $cursorClause
            ORDER BY t.occurred_at ASC, t.id ASC
            LIMIT :pageSize
            """.trimIndent()
        ).bind("userId", userId).bind("pageSize", properties.exportPageSize)
        if (cursor != null) {
            spec = spec.bind("cursorTime", OffsetDateTime.ofInstant(cursor.occurredAt, java.time.ZoneOffset.UTC))
                .bind("cursorId", cursor.id)
        }
        return spec.map { row, _ ->
            val occurredAt = instant(row, "occurred_at")
            ExportTransactionCursor(
                uuid(row, "id"),
                occurredAt,
                ExportTransaction(
                    decimal(row, "amount"), text(row, "currency"), decimal(row, "amount_myr"),
                    decimal(row, "fx_rate"), nullableText(row, "merchant"), nullableText(row, "category"),
                    nullableText(row, "description"), text(row, "source"), occurredAt,
                    instant(row, "created_at")
                )
            )
        }.all().collectList()
    }

    fun receipts(userId: UUID): Flux<ExportReceipt> = databaseClient.sql(
        """
        SELECT r.id, r.status, r.confidence, r.extracted_data, r.raw_ocr_text, r.created_at,
               COALESCE((SELECT jsonb_agg(jsonb_build_object(
                    'id', i.id, 'name', i.name, 'quantity', i.quantity,
                    'unitPrice', i.unit_price, 'lineTotal', i.line_total,
                    'createdAt', i.created_at) ORDER BY i.created_at, i.id)
                 FROM receipt_items i WHERE i.receipt_extraction_id = r.id), '[]'::jsonb) AS items
        FROM receipt_extractions r WHERE r.user_id = :userId
        ORDER BY r.created_at ASC, r.id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportReceipt(
            uuid(row, "id"), text(row, "status"), text(row, "confidence"), json(row, "extracted_data"),
            text(row, "raw_ocr_text"), instant(row, "created_at"), json(row, "items")
        )
    }.all()

    fun statements(userId: UUID): Flux<ExportStatement> = databaseClient.sql(
        """
        SELECT u.id, u.file_name, u.status, u.created_at, u.confirmed_at,
               COALESCE((SELECT jsonb_agg(jsonb_build_object(
                    'id', r.id, 'occurredAt', r.occurred_at, 'description', r.description,
                    'merchantName', r.merchant_name, 'amount', r.amount, 'currency', r.currency,
                    'direction', r.direction, 'suggestedCategory', c.name,
                    'categorisationConfidence', r.categorisation_confidence,
                    'status', r.status, 'createdAt', r.created_at)
                    ORDER BY r.occurred_at, r.id)
                 FROM statement_rows r LEFT JOIN categories c ON c.id = r.suggested_category_id
                 WHERE r.upload_id = u.id), '[]'::jsonb) AS rows
        FROM statement_uploads u WHERE u.user_id = :userId
        ORDER BY u.created_at ASC, u.id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportStatement(
            uuid(row, "id"), text(row, "file_name"), text(row, "status"), instant(row, "created_at"),
            nullableInstant(row, "confirmed_at"), json(row, "rows")
        )
    }.all()

    fun gmailConnections(userId: UUID): Flux<ExportGmailConnection> = databaseClient.sql(
        """
        SELECT provider_email, scopes, status, connected_at, disconnected_at, updated_at
        FROM gmail_connections WHERE user_id = :userId ORDER BY connected_at ASC, id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportGmailConnection(
            text(row, "provider_email"), text(row, "scopes"), text(row, "status"),
            instant(row, "connected_at"), nullableInstant(row, "disconnected_at"), instant(row, "updated_at")
        )
    }.all()

    fun emailExtractions(userId: UUID): Flux<ExportEmailExtraction> = databaseClient.sql(
        """
        SELECT e.id, e.sender, e.subject, e.received_at, e.merchant_name, e.amount, e.currency,
               e.occurred_at, c.name AS suggested_category, e.categorisation_confidence,
               e.status, e.created_at
        FROM email_extractions e LEFT JOIN categories c ON c.id = e.suggested_category_id
        WHERE e.user_id = :userId ORDER BY e.received_at ASC, e.id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportEmailExtraction(
            uuid(row, "id"), text(row, "sender"), text(row, "subject"), instant(row, "received_at"),
            text(row, "merchant_name"), decimal(row, "amount"), text(row, "currency"),
            instant(row, "occurred_at"), nullableText(row, "suggested_category"),
            nullableText(row, "categorisation_confidence"), text(row, "status"), instant(row, "created_at")
        )
    }.all()

    fun bills(userId: UUID): Flux<ExportBill> = databaseClient.sql(
        """
        SELECT b.id, b.merchant_name, b.status, b.currency, b.subtotal, b.tax_amount,
               b.service_charge, b.total_amount, b.expires_at, b.created_at, b.updated_at,
               COALESCE((SELECT jsonb_agg(jsonb_build_object(
                    'id', i.id, 'name', i.name, 'quantity', i.quantity,
                    'unitPrice', i.unit_price, 'lineTotal', i.line_total,
                    'createdAt', i.created_at) ORDER BY i.created_at, i.id)
                 FROM bill_items i WHERE i.bill_id = b.id), '[]'::jsonb) AS items,
               COALESCE((SELECT jsonb_agg(jsonb_build_object(
                    'id', p.id, 'displayName', p.display_name, 'subtotalShare', p.subtotal_share,
                    'taxShare', p.tax_share, 'serviceChargeShare', p.service_charge_share,
                    'totalOwed', p.total_owed, 'paid', p.is_paid,
                    'joinedAt', p.joined_at, 'updatedAt', p.updated_at) ORDER BY p.joined_at, p.id)
                 FROM bill_participants p WHERE p.bill_id = b.id), '[]'::jsonb) AS participants,
               COALESCE((SELECT jsonb_agg(jsonb_build_object(
                    'id', cl.id, 'participantId', cl.participant_id, 'billItemId', cl.bill_item_id,
                    'allocatedAmount', cl.allocated_amount, 'selectedAt', cl.selected_at)
                    ORDER BY cl.selected_at, cl.id)
                 FROM bill_item_claims cl JOIN bill_participants p ON p.id = cl.participant_id
                 WHERE p.bill_id = b.id), '[]'::jsonb) AS claims
        FROM bills b WHERE b.owner_user_id = :userId ORDER BY b.created_at ASC, b.id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportBill(
            uuid(row, "id"), nullableText(row, "merchant_name"), text(row, "status"), text(row, "currency"),
            decimal(row, "subtotal"), decimal(row, "tax_amount"), decimal(row, "service_charge"),
            decimal(row, "total_amount"), instant(row, "expires_at"), instant(row, "created_at"),
            instant(row, "updated_at"), json(row, "items"), json(row, "participants"), json(row, "claims")
        )
    }.all()

    fun insights(userId: UUID): Flux<ExportInsight> = databaseClient.sql(
        """SELECT period_start, period_end, content, generated_at FROM insights
           WHERE user_id = :userId ORDER BY period_start ASC, period_end ASC, id ASC"""
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportInsight(
            requireNotNull(row.get("period_start", LocalDate::class.java)),
            requireNotNull(row.get("period_end", LocalDate::class.java)),
            json(row, "content"), instant(row, "generated_at")
        )
    }.all()

    fun anomalies(userId: UUID): Flux<ExportAnomaly> = databaseClient.sql(
        """
        SELECT s.algorithm, s.model_version, s.anomaly_score, s.threshold, s.cold_start,
               s.is_anomaly, s.title, s.explanation, s.processed_at, a.status AS alert_status
        FROM anomaly_transaction_scores s LEFT JOIN anomaly_alerts a ON a.id = s.alert_id
        WHERE s.user_id = :userId ORDER BY s.processed_at ASC, s.transaction_id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportAnomaly(
            text(row, "algorithm"), requireNotNull(row.get("model_version", Integer::class.java)).toInt(),
            decimal(row, "anomaly_score"), decimal(row, "threshold"), bool(row, "cold_start"),
            bool(row, "is_anomaly"), text(row, "title"), text(row, "explanation"),
            instant(row, "processed_at"), nullableText(row, "alert_status")
        )
    }.all()

    fun anomalyAlerts(userId: UUID): Flux<ExportAnomalyAlert> = databaseClient.sql(
        """
        SELECT anomaly_score, threshold, status, created_at
        FROM anomaly_alerts WHERE user_id = :userId ORDER BY created_at ASC, id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportAnomalyAlert(
            decimal(row, "anomaly_score"), decimal(row, "threshold"),
            text(row, "status"), instant(row, "created_at")
        )
    }.all()

    fun merchantPreferences(userId: UUID): Flux<ExportMerchantPreference> = databaseClient.sql(
        """
        SELECT m.name AS merchant, c.name AS category, p.source, p.created_at, p.updated_at
        FROM user_merchant_category_preferences p JOIN merchants m ON m.id = p.merchant_id
        JOIN categories c ON c.id = p.category_id WHERE p.user_id = :userId
        ORDER BY p.created_at ASC, p.merchant_id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportMerchantPreference(
            text(row, "merchant"), text(row, "category"), text(row, "source"),
            instant(row, "created_at"), instant(row, "updated_at")
        )
    }.all()

    fun paymentQrProfiles(userId: UUID): Flux<ExportPaymentQrProfile> = databaseClient.sql(
        """
        SELECT id, provider, display_name, qr_image_url, qr_payload, is_default, created_at
        FROM payment_qr_profiles WHERE user_id = :userId ORDER BY created_at ASC, id ASC
        """.trimIndent()
    ).bind("userId", userId).fetchSized().map { row, _ ->
        ExportPaymentQrProfile(
            uuid(row, "id"), text(row, "provider"), text(row, "display_name"),
            nullableText(row, "qr_image_url"), nullableText(row, "qr_payload"),
            bool(row, "is_default"), instant(row, "created_at")
        )
    }.all()

    private fun DatabaseClient.GenericExecuteSpec.fetchSized(): DatabaseClient.GenericExecuteSpec =
        filter { statement, execute ->
            statement.fetchSize(properties.exportPageSize)
            execute.execute(statement)
        }

    private fun json(row: Row, name: String): JsonNode {
        val value = requireNotNull(row.get(name))
        val raw = if (value is Json) value.asString() else value.toString()
        return objectMapper.readTree(raw)
    }

    private fun uuid(row: Row, name: String) = requireNotNull(row.get(name, UUID::class.java))
    private fun text(row: Row, name: String) = requireNotNull(row.get(name, String::class.java))
    private fun nullableText(row: Row, name: String) = row.get(name, String::class.java)
    private fun decimal(row: Row, name: String) = requireNotNull(row.get(name, BigDecimal::class.java))
    private fun bool(row: Row, name: String) = requireNotNull(row.get(name, java.lang.Boolean::class.java)).booleanValue()
    private fun instant(row: Row, name: String) = requireNotNull(nullableInstant(row, name))
    private fun nullableInstant(row: Row, name: String): Instant? =
        row.get(name, OffsetDateTime::class.java)?.toInstant()
}

private data class ExportTransactionCursor(
    val id: UUID,
    val occurredAt: Instant,
    val value: ExportTransaction
)
