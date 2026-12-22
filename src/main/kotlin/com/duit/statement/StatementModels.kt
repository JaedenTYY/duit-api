package com.duit.statement

import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

enum class StatementUploadStatus { pending, confirmed }
enum class StatementRowStatus { pending, imported, skipped, transaction_deleted }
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
    val userId: UUID,
    val sourceRowIndex: Int,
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
    val transactionId: UUID?,
    val transactionOccurredAt: Instant?
)

data class CategorisedStatementDraft(
    val draft: StatementDraftRow,
    val rowHash: String,
    val suggestedCategoryId: UUID?,
    val categorisationConfidence: String?,
    val sourceRowIndex: Int = 0
)

data class StatementRowResponse(
    val id: UUID,
    val sourceRowIndex: Int,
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
    val transactionId: UUID?,
    val transactionOccurredAt: Instant?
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
    @field:NoDuplicateStatementRowIds
    @field:io.swagger.v3.oas.annotations.media.Schema(
        requiredMode = io.swagger.v3.oas.annotations.media.Schema.RequiredMode.NOT_REQUIRED,
        description = "Rows selected for import. Omitted or empty rows are rejected by statement domain validation."
    )
    val rows: List<ConfirmStatementRow> = emptyList()
)

data class ConfirmStatementRow(
    val rowId: UUID,
    val categoryId: UUID? = null,
    val rememberMerchantCategory: Boolean = false,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val fxRate: String? = null
)

data class StatementImportResponse(
    val uploadId: UUID,
    val importedCount: Int,
    val skippedCount: Int,
    val transactionIds: List<UUID>
)

fun StatementRow.toResponse() = StatementRowResponse(
    id = id,
    sourceRowIndex = sourceRowIndex,
    occurredAt = occurredAt,
    description = description,
    merchantName = merchantName,
    amount = amount.toPlainString(),
    currency = currency,
    direction = direction,
    suggestedCategoryId = suggestedCategoryId,
    suggestedCategoryName = suggestedCategoryName,
    categorisationConfidence = categorisationConfidence,
    status = status,
    transactionId = transactionId,
    transactionOccurredAt = transactionOccurredAt
)

open class StatementValidationException(message: String) : RuntimeException(message)

/** The statement itself is the problem, so the user is told why; other bad rows are the AI's mistake. */
class StatementContentException(message: String) : StatementValidationException(message)
class StatementNotFoundException(message: String) : RuntimeException(message)
class StatementConflictException(message: String) : RuntimeException(message)
