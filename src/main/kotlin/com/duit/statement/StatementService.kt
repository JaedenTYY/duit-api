package com.duit.statement

import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.merchant.SemanticCallMode
import com.duit.transaction.TransactionService
import kotlinx.coroutines.reactor.mono
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import com.duit.provider.operationDeadline
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.ConsumedRateLimitPermit
import com.duit.privacy.DeletionGuard

@Service
class StatementService(
    private val repository: StatementRepository,
    private val persistenceService: StatementPersistenceService,
    private val pdfValidator: StatementPdfValidator,
    private val textExtractor: PdfStatementTextExtractor,
    private val parsingService: StatementParsingService,
    private val hashingService: StatementHashingService,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val rateLimitCoordinator: RateLimitCoordinator,
    private val deletionGuard: DeletionGuard
) {
    fun upload(
        userId: UUID,
        originalFileName: String,
        contentType: String?,
        bytes: ByteArray,
        permit: ConsumedRateLimitPermit
    ): Mono<StatementUploadResponse> {
        val fileName = sanitizeFileName(originalFileName)
        pdfValidator.validate(fileName, contentType, bytes)
        val fileHash = hashingService.fileHash(bytes)

        return deletionGuard.ensureActive(userId).then(repository.findUploadByHash(userId, fileHash))
            .flatMap(::withRows)
            .switchIfEmpty(
                rateLimitCoordinator.protectAfterRateCheck(permit) {
                    val rawText = if (parsingService.isMockMode()) {
                        Mono.just("")
                    } else {
                        textExtractor.extract(bytes)
                            .flatMap { text ->
                                when {
                                    text.isBlank() -> Mono.error(
                                        StatementValidationException("PDF contains no extractable text")
                                    )
                                    text.length > MAX_STATEMENT_TEXT_LENGTH -> Mono.error(
                                        StatementValidationException("Extracted statement text is too large")
                                    )
                                    else -> Mono.just(text)
                                }
                            }
                    }
                    rawText
                        .flatMap(parsingService::parse)
                        .flatMap { drafts ->
                            when {
                                drafts.isEmpty() -> Mono.error(
                                    StatementValidationException("No transaction rows were found")
                                )
                                drafts.size > MAX_STATEMENT_ROWS -> Mono.error(
                                    StatementValidationException("A statement can contain at most 500 transaction rows")
                                )
                                else -> categorise(userId, drafts)
                            }
                        }
                        .operationDeadline(240)
                        .onErrorMap(java.util.concurrent.TimeoutException::class.java) {
                            com.duit.provider.ProviderFailure(com.duit.provider.ProviderFailureReason.TIMEOUT)
                        }
                        .flatMap { rows ->
                            deletionGuard.ensureActive(userId).then(
                                persistenceService.saveDraft(userId, fileName, fileHash, rows)
                            )
                                .onErrorResume(DuplicateKeyException::class.java) {
                                    repository.findUploadByHash(userId, fileHash)
                                }
                        }
                        .flatMap(::withRows)
                }
            )
    }

    fun get(userId: UUID, uploadId: UUID): Mono<StatementUploadResponse> =
        repository.findUpload(userId, uploadId)
            .switchIfEmpty(Mono.error(StatementNotFoundException("Statement upload not found")))
            .flatMap(::withRows)

    fun rows(userId: UUID, uploadId: UUID): Mono<List<StatementRowResponse>> =
        repository.findUpload(userId, uploadId)
            .switchIfEmpty(Mono.error(StatementNotFoundException("Statement upload not found")))
            .flatMap { repository.findRows(uploadId).map { row -> row.toResponse() }.collectList() }

    fun delete(userId: UUID, uploadId: UUID): Mono<Void> =
        repository.findUpload(userId, uploadId)
            .switchIfEmpty(Mono.error(StatementNotFoundException("Statement upload not found")))
            .flatMap { upload ->
                if (upload.status == StatementUploadStatus.confirmed) {
                    Mono.error(StatementConflictException("Confirmed statement uploads cannot be deleted"))
                } else {
                    repository.deletePending(userId, uploadId).then()
                }
            }

    private fun categorise(
        userId: UUID,
        drafts: List<StatementDraftRow>
    ): Mono<List<CategorisedStatementDraft>> =
        Flux.fromIterable(drafts.withIndex())
            .concatMap { indexed ->
                val draft = indexed.value
                mono {
                    categoryResolutionService.resolveByMerchantName(
                        userId,
                        draft.merchantName,
                        SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
                    )
                }
                    .map { result ->
                        CategorisedStatementDraft(
                            draft = draft,
                            sourceRowIndex = indexed.index,
                            rowHash = hashingService.rowHash(draft),
                            suggestedCategoryId = result.categoryId,
                            categorisationConfidence = result.confidence?.name
                        )
                    }
            }
            .collectList()

    private fun withRows(upload: StatementUpload): Mono<StatementUploadResponse> =
        repository.findRows(upload.id)
            .map { it.toResponse() }
            .collectList()
            .map { rows ->
                StatementUploadResponse(
                    id = upload.id,
                    fileName = upload.fileName,
                    status = upload.status,
                    createdAt = upload.createdAt,
                    confirmedAt = upload.confirmedAt,
                    rows = rows
                )
            }

    private fun sanitizeFileName(fileName: String): String {
        val sanitized = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (sanitized.isEmpty() || sanitized.length > 255) {
            throw StatementValidationException("Invalid PDF file name")
        }
        return sanitized
    }

    companion object {
        private const val MAX_STATEMENT_TEXT_LENGTH = 120_000
        private const val MAX_STATEMENT_ROWS = 500
    }
}

@Service
class StatementImportService(
    private val repository: StatementRepository,
    private val transactionService: TransactionService,
    private val deletionGuard: DeletionGuard
) {
    @Transactional
    fun confirm(
        userId: UUID,
        uploadId: UUID,
        request: ConfirmStatementRequest
    ): Mono<StatementImportResponse> {
        val selections = request.rows.distinctBy { it.rowId }
        if (selections.isEmpty()) {
            return Mono.error(StatementValidationException("Select at least one statement row"))
        }
        if (selections.size != request.rows.size || selections.size > 500) {
            return Mono.error(StatementValidationException("Statement row selection is invalid"))
        }

        return deletionGuard.ensureActive(userId).then(repository.findUploadForUpdate(userId, uploadId))
            .switchIfEmpty(Mono.error(StatementNotFoundException("Statement upload not found")))
            .flatMap { upload ->
                repository.findRows(upload.id, lock = true).collectList()
                    .flatMap rows@{ allRows ->
                        if (upload.status == StatementUploadStatus.confirmed) {
                            return@rows existingSummary(upload.id, allRows)
                        }
                        val rowsById = allRows.associateBy { it.id }
                        val selectedRows = selections.map { selection ->
                            val row = rowsById[selection.rowId]
                                ?: throw StatementValidationException("Selected row does not belong to this upload")
                            if (row.status != StatementRowStatus.pending) {
                                throw StatementConflictException("Selected row is no longer pending")
                            }
                            selection to row
                        }

                        selectedRows.forEach { (_, row) ->
                            if (row.direction != StatementDirection.debit) {
                                throw StatementValidationException(
                                    "Statement credits are not supported for expense import"
                                )
                            }
                            if (row.currency != "MYR") {
                                throw StatementValidationException(
                                    "Only MYR rows can be imported until statement FX rates are available"
                                )
                            }
                        }

                        Flux.fromIterable(selectedRows)
                            .concatMap { (selection, row) ->
                                val categoryId = selection.categoryId
                                    ?: row.suggestedCategoryId.takeIf {
                                        row.categorisationConfidence == "HIGH"
                                    }
                                mono {
                                    transactionService.createImportedTransaction(
                                        userId = userId,
                                        amount = row.amount,
                                        merchantName = row.merchantName,
                                        categoryId = categoryId,
                                        description = row.description,
                                        occurredAt = row.occurredAt,
                                        source = "statement",
                                        rememberMerchantCategory = selection.rememberMerchantCategory,
                                        preferenceSource = UserMerchantCategoryPreferenceSource.STATEMENT_REVIEW
                                    )
                                }.flatMap { transaction ->
                                    repository.markImported(
                                        row.id,
                                        userId,
                                        transaction.id,
                                        transaction.occurredAt
                                    )
                                        .thenReturn(transaction.id)
                                }
                            }
                            .collectList()
                            .flatMap { transactionIds ->
                                repository.markRemainingSkipped(upload.id)
                                    .flatMap { skipped ->
                                        repository.confirmUpload(upload.id)
                                            .thenReturn(
                                                StatementImportResponse(
                                                    uploadId = upload.id,
                                                    importedCount = transactionIds.size,
                                                    skippedCount = skipped.toInt(),
                                                    transactionIds = transactionIds
                                                )
                                            )
                                    }
                            }
                    }
            }
    }

    private fun existingSummary(
        uploadId: UUID,
        rows: List<StatementRow>
    ): Mono<StatementImportResponse> = Mono.just(
        StatementImportResponse(
            uploadId = uploadId,
            importedCount = rows.count { it.status == StatementRowStatus.imported },
            skippedCount = rows.count { it.status == StatementRowStatus.skipped },
            transactionIds = rows.mapNotNull { it.transactionId }
        )
    )
}
