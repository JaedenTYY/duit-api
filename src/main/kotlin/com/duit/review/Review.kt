package com.duit.review

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.privacy.DeletionGuard
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.math.BigDecimal
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

data class ReviewTransactionResponse(
    val id: UUID,
    val label: String,
    val amount: String,
    val currency: String,
    val source: String,
    val occurredAt: Instant,
    val version: Long
)

data class ReviewItemResponse(
    @field:Schema(description = "Stable id for dismissing this suggestion.")
    val key: String,
    @field:Schema(allowableValues = ["same_purchase", "maybe_transfer"])
    val type: String,
    val transactions: List<ReviewTransactionResponse>
)

data class DismissReviewItemRequest(
    @field:Pattern(regexp = KEY_PATTERN, message = "Unknown review item")
    val key: String
)

data class DismissReviewItemResponse(val dismissed: Boolean)

private const val UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
private const val KEY_PATTERN = "^(duplicate:$UUID_PATTERN:$UUID_PATTERN|transfer:$UUID_PATTERN)$"

data class ReviewRow(val candidate: MatchCandidate, val label: String, val isTransfer: Boolean, val version: Long)

@Repository
class ReviewRepository(private val databaseClient: DatabaseClient) {
    fun recent(userId: UUID, since: Instant) = databaseClient.sql(
        """
        SELECT t.id, t.source, t.amount, t.currency, t.amount_myr, t.occurred_at, t.version,
               m.name AS merchant_name, t.description,
               (c.name = 'Transfer' AND c.is_system) AS is_transfer
        FROM transactions t
        LEFT JOIN merchants m ON m.id = t.merchant_id
        LEFT JOIN categories c ON c.id = t.category_id
        WHERE t.user_id = :userId AND t.occurred_at >= :since
        ORDER BY t.occurred_at, t.id
        LIMIT 2000
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("since", since)
        .map { row, _ ->
            val merchant = row.get("merchant_name", String::class.java)
            val description = row.get("description", String::class.java)
            ReviewRow(
                MatchCandidate(
                    id = requireNotNull(row.get("id", UUID::class.java)),
                    source = requireNotNull(row.get("source", String::class.java)),
                    amount = requireNotNull(row.get("amount", BigDecimal::class.java)),
                    currency = requireNotNull(row.get("currency", String::class.java)),
                    amountMyr = requireNotNull(row.get("amount_myr", BigDecimal::class.java)),
                    occurredAt = requireNotNull(row.get("occurred_at", Instant::class.java)),
                    text = listOfNotNull(merchant, description).joinToString(" ")
                ),
                label = merchant ?: description ?: "Expense",
                isTransfer = row.get("is_transfer", java.lang.Boolean::class.java)?.booleanValue() ?: false,
                version = requireNotNull(row.get("version", java.lang.Long::class.java)).toLong()
            )
        }
        .all()

    fun dismissedKeys(userId: UUID) = databaseClient.sql("SELECT item_key FROM review_dismissals WHERE user_id = :userId")
        .bind("userId", userId)
        .map { row, _ -> requireNotNull(row.get("item_key", String::class.java)) }
        .all()

    fun dismiss(userId: UUID, key: String) = databaseClient.sql(
        "INSERT INTO review_dismissals(user_id, item_key) VALUES (:userId, :key) ON CONFLICT DO NOTHING"
    )
        .bind("userId", userId)
        .bind("key", key)
        .fetch()
        .rowsUpdated()
}

@Service
class ReviewService(private val repository: ReviewRepository, private val deletionGuard: DeletionGuard) {
    suspend fun list(userId: UUID, now: Instant = Instant.now()): List<ReviewItemResponse> {
        // shortcut: looks back 60 days in memory (at most 2000 rows); page through time if people keep years of history here.
        val rows = repository.recent(userId, now.minus(60, ChronoUnit.DAYS)).collectList().awaitSingle()
        val dismissed = repository.dismissedKeys(userId).collectList().awaitSingle().toSet()
        val byId = rows.associateBy { it.candidate.id }
        val spending = rows.filterNot { it.isTransfer }

        val duplicates = PurchaseMatcher.pairs(spending.map { it.candidate }).map { (a, b) ->
            val (first, second) = listOf(a.id, b.id).sortedBy { it.toString() }
            ReviewItemResponse(
                key = "duplicate:$first:$second",
                type = "same_purchase",
                transactions = listOf(a, b).map { byId.getValue(it.id).toResponse() }
            )
        }
        val transfers = spending.filter { TransferWording.looksLikeTransfer(it.candidate.text) }.map {
            ReviewItemResponse(key = "transfer:${it.candidate.id}", type = "maybe_transfer", transactions = listOf(it.toResponse()))
        }
        return (duplicates + transfers).filterNot { it.key in dismissed }
    }

    suspend fun dismiss(userId: UUID, key: String) {
        deletionGuard.ensureActiveSuspend(userId)
        repository.dismiss(userId, key).awaitSingle()
    }

    private fun ReviewRow.toResponse() = ReviewTransactionResponse(
        id = candidate.id,
        label = label,
        amount = candidate.amount.toPlainString(),
        currency = candidate.currency,
        source = candidate.source,
        occurredAt = candidate.occurredAt,
        version = version
    )
}

@RestController
@RequestMapping("/review")
class ReviewController(private val service: ReviewService) {
    @GetMapping
    suspend fun listReviewItems(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<ReviewItemResponse>> = service.list(userId).toApiResponse(exchange)

    @PostMapping("/dismissals")
    suspend fun dismissReviewItem(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: DismissReviewItemRequest,
        exchange: ServerWebExchange
    ): ApiResponse<DismissReviewItemResponse> {
        service.dismiss(userId, request.key)
        return DismissReviewItemResponse(dismissed = true).toApiResponse(exchange)
    }
}
