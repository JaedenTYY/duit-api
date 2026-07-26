package com.duit.statement

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

enum class StatementUploadStatus { pending, confirmed }
enum class StatementRowStatus { pending, imported, skipped }
enum class StatementDirection { debit, credit }

data class StatementUpload(
    val id: UUID,
    val userId: UUID,
    val fileName: String,
    val fileHash: String,
    val status: StatementUploadStatus,
    val createdAt: Instant,
    val confirmedAt: Instant?
)

data class StatementDraftRow(
    val occurredAt: Instant,
    val description: String,
    val merchantName: String,
    val amount: BigDecimal,
    val currency: String,
    val direction: StatementDirection
)

data class StatementRow(
    val id: UUID,
    val uploadId: UUID,
    val rowHash: String,
    val occurredAt: Instant,
    val description: String,
    val merchantName: String,
    val amount: BigDecimal,
    val currency: String,
    val direction: StatementDirection,
    val suggestedCategoryId: UUID?,
    val suggestedCategoryName: String?,
    val categorisationConfidence: String?,
    val status: StatementRowStatus,
    val transactionId: UUID?
)

data class CategorisedStatementDraft(
    val draft: StatementDraftRow,
    val rowHash: String,
    val suggestedCategoryId: UUID?,
    val categorisationConfidence: String?
)

data class StatementRowResponse(
    val id: UUID,
    val occurredAt: Instant,
    val description: String,
    val merchantName: String,
    val amount: String,
    val currency: String,
    val direction: StatementDirection,
    val suggestedCategoryId: UUID?,
    val suggestedCategoryName: String?,
    val categorisationConfidence: String?,
    val status: StatementRowStatus,
    val transactionId: UUID?
)

data class StatementUploadResponse(
    val id: UUID,
    val fileName: String,
    val status: StatementUploadStatus,
    val createdAt: Instant,
    val confirmedAt: Instant?,
    val rows: List<StatementRowResponse>
)

data class ConfirmStatementRequest(
    val rows: List<ConfirmStatementRow> = emptyList()
)

data class ConfirmStatementRow(
    val rowId: UUID,
    val categoryId: UUID? = null,
    val rememberMerchantCategory: Boolean = false
)

data class StatementImportResponse(
    val uploadId: UUID,
    val importedCount: Int,
    val skippedCount: Int,
    val transactionIds: List<UUID>
)

fun StatementRow.toResponse() = StatementRowResponse(
    id = id,
    occurredAt = occurredAt,
    description = description,
    merchantName = merchantName,
    amount = amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString(),
    currency = currency,
    direction = direction,
    suggestedCategoryId = suggestedCategoryId,
    suggestedCategoryName = suggestedCategoryName,
    categorisationConfidence = categorisationConfidence,
    status = status,
    transactionId = transactionId
)

class StatementValidationException(message: String) : RuntimeException(message)
class StatementNotFoundException(message: String) : RuntimeException(message)
class StatementConflictException(message: String) : RuntimeException(message)
