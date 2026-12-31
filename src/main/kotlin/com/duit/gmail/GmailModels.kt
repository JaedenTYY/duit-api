package com.duit.gmail

import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.media.Schema

const val GMAIL_READONLY_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"

enum class GmailConnectionStatus { connected, disconnected }
enum class EmailExtractionStatus { pending, confirmed, skipped, transaction_deleted }

data class GmailConnection(
    val id: UUID,
    val userId: UUID,
    val providerEmail: String,
    val encryptedRefreshToken: String?,
    val scopes: String,
    val status: GmailConnectionStatus,
    val connectedAt: Instant,
    val disconnectedAt: Instant?
)

data class GmailStatusResponse(
    val connected: Boolean,
    @field:Schema(description = "Google ended this access; connect again.")
    val needsReconnect: Boolean,
    val provider: String,
    val providerEmail: String?,
    val scopes: List<String>,
    val connectedAt: Instant?
)

data class GmailConnectResponse(
    val connected: Boolean,
    val authorizationUrl: String?
)

data class GmailMessage(
    val messageId: String,
    val sender: String,
    val subject: String,
    val receivedAt: Instant,
    val body: String
)

data class ParsedEmailReceipt(
    val merchantName: String,
    val amount: BigDecimal,
    val currency: String,
    val occurredAt: Instant
)

data class EmailExtraction(
    val id: UUID,
    val userId: UUID,
    val gmailMessageId: String,
    val sender: String,
    val subject: String,
    val receivedAt: Instant,
    val merchantName: String,
    val amount: BigDecimal,
    val currency: String,
    val occurredAt: Instant,
    val suggestedCategoryId: UUID?,
    val suggestedCategoryName: String?,
    val categorisationConfidence: String?,
    val status: EmailExtractionStatus,
    val transactionId: UUID?,
    val createdAt: Instant,
    val transactionOccurredAt: Instant? = null,
    val possibleDuplicate: PossibleDuplicate? = null
)

/** An existing expense that may be this same purchase from another source. Only a hint: the user decides. */
data class PossibleDuplicate(
    val transactionId: UUID,
    val merchantName: String?,
    val amount: BigDecimal,
    val currency: String,
    val occurredAt: Instant,
    val source: String
)

data class PossibleDuplicateResponse(
    val transactionId: UUID,
    val merchantName: String?,
    val amount: String,
    val currency: String,
    val occurredAt: Instant,
    val source: String
)

data class EmailExtractionResponse(
    val id: UUID,
    val sender: String,
    val subject: String,
    val receivedAt: Instant,
    val merchantName: String,
    val amount: String,
    val currency: String,
    val occurredAt: Instant,
    val suggestedCategoryId: UUID?,
    val suggestedCategoryName: String?,
    val categorisationConfidence: String?,
    val status: EmailExtractionStatus,
    val transactionId: UUID?,
    val createdAt: Instant,
    val possibleDuplicate: PossibleDuplicateResponse? = null
)

data class GmailSyncResponse(
    val discoveredCount: Int,
    val createdCount: Int,
    val duplicateCount: Int,
    val ignoredCount: Int
)

data class GmailDisconnectRequest(
    @field:Schema(defaultValue = "false", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val deleteExtractions: Boolean = false
)

data class GmailDisconnectResponse(
    val disconnected: Boolean
)

data class ConfirmEmailExtractionRequest(
    val categoryId: UUID? = null,
    val rememberMerchantCategory: Boolean = false,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val fxRate: String? = null
)

fun EmailExtraction.toResponse() = EmailExtractionResponse(
    id = id,
    sender = sender,
    subject = subject,
    receivedAt = receivedAt,
    merchantName = merchantName,
    amount = amount.toPlainString(),
    currency = currency,
    occurredAt = occurredAt,
    suggestedCategoryId = suggestedCategoryId,
    suggestedCategoryName = suggestedCategoryName,
    categorisationConfidence = categorisationConfidence,
    status = status,
    transactionId = transactionId,
    createdAt = createdAt,
    possibleDuplicate = possibleDuplicate?.let {
        PossibleDuplicateResponse(
            transactionId = it.transactionId,
            merchantName = it.merchantName,
            amount = it.amount.toPlainString(),
            currency = it.currency,
            occurredAt = it.occurredAt,
            source = it.source
        )
    }
)

open class GmailConnectionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Google says this access has ended: revoked, or expired after 7 days while the Google app is in Testing. */
class GmailReconnectException : GmailConnectionException("Reconnect Gmail to restore access")
class GmailExtractionNotFoundException(message: String) : RuntimeException(message)
class GmailExtractionConflictException(message: String) : RuntimeException(message)
class GmailValidationException(message: String) : RuntimeException(message)
class GmailLocalPersistenceException(cause: Throwable) :
    RuntimeException("Local Gmail credential erasure failed", cause)
class GmailProviderNon2xxException : RuntimeException("Gmail provider revocation returned non-success")
