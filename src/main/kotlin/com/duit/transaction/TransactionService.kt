package com.duit.transaction

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.ReportingPeriodPolicy
import com.duit.financial.SupportedCurrency
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.merchant.SemanticCallMode
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import com.duit.privacy.DeletionGuard
import kotlinx.coroutines.reactor.awaitSingleOrNull

@Service
class TransactionService(
    private val transactionRepository: TransactionRepository,
    private val transactionMutationRepository: TransactionMutationRepository,
    private val transactionProvenanceRepository: TransactionProvenanceRepository,
    private val transactionSummaryRepository: TransactionSummaryRepository,
    private val merchantService: MerchantService,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val preferenceService: UserMerchantCategoryPreferenceService,
    private val postWriteProcessors: List<TransactionPostWriteProcessor>,
    private val deletionGuard: DeletionGuard,
    private val reportingPeriodPolicy: ReportingPeriodPolicy,
    private val manualTransactionCommandPolicy: ManualTransactionCommandPolicy,
    private val responseAssembler: TransactionResponseAssembler
) {
    suspend fun getTransactions(
        userId: UUID,
        limit: Int,
        cursor: Instant?,
        cursorId: UUID?
    ): TransactionPageResponse {
        val pageSize = limit + 1
        val transactionsFlow = if (cursor != null && cursorId != null) {
            transactionRepository.findByUserIdCursor(userId, cursor, cursorId, pageSize)
        } else {
            transactionRepository.findByUserIdFirstPage(userId, pageSize)
        }

        val allTransactions = transactionsFlow.toList()
        val hasMore = allTransactions.size > limit
        val resultTransactions = if (hasMore) allTransactions.take(limit) else allTransactions

        val responseList = responseAssembler.toResponses(resultTransactions)
        
        val lastItem = resultTransactions.lastOrNull()
        return TransactionPageResponse(
            transactions = responseList,
            nextCursor = lastItem?.occurredAt?.toString(),
            nextCursorId = lastItem?.id?.toString(),
            hasMore = hasMore
        )
    }

    fun lockForBillSplit(owner: UUID, transactionId: UUID) =
        transactionMutationRepository.findForUpdate(transactionId, owner)

    suspend fun getTransaction(userId: UUID, transactionId: UUID): TransactionResponse {
        val transaction = transactionRepository.findByIdAndUserId(transactionId, userId)
            ?: throw TransactionNotFoundException("Transaction not found or access denied")
        return responseAssembler.toResponse(transaction)
    }

    @Transactional
    suspend fun createTransaction(userId: UUID, request: CreateTransactionRequest): TransactionResponse {
        return createNormalizedTransaction(userId, manualTransactionCommandPolicy.normalize(request))
    }

    suspend fun createNormalizedTransaction(
        userId: UUID,
        command: NormalizedManualTransactionCommand
    ): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val conversion = command.conversion

        command.categoryId?.let { preferenceService.requireCategory(it) }
        val merchantLookup = command.merchantDisplayName?.let {
            merchantService.findOrCreate(
                userId,
                it,
                if (command.categoryId == null) {
                    SemanticCallMode.INTERACTIVE
                } else {
                    SemanticCallMode.NO_PROVIDER_CALL
                }
            )
        }
        val merchant = merchantLookup?.merchant
        val categorisation = merchant?.takeIf { command.categoryId == null }?.let {
            merchantLookup.semanticCategorisation
                ?: categoryResolutionService.resolveForMerchant(
                    userId,
                    it,
                    SemanticCallMode.INTERACTIVE
                )
        }
        val merchantId = merchant?.id
        
        // Use categorisation if categoryId is not provided
        val finalCategoryId = command.categoryId ?: categorisation?.categoryId?.takeIf {
            categorisation.isAutomaticCategory()
        }

        val transaction = Transaction(
            userId = userId,
            amount = conversion.amount,
            currency = conversion.currency.name,
            amountMyr = conversion.amountMyr,
            fxRate = conversion.fxRate,
            merchantId = merchantId,
            categoryId = finalCategoryId,
            description = command.description,
            occurredAt = command.occurredAt,
            source = "manual"
        )

        deletionGuard.ensureActiveSuspend(userId)
        val saved = transactionRepository.save(transaction)
        if (command.rememberMerchantCategory && merchant?.id != null && finalCategoryId != null) {
            preferenceService.upsert(
                userId = userId,
                merchantId = merchant.id,
                categoryId = finalCategoryId,
                source = UserMerchantCategoryPreferenceSource.TRANSACTION_CREATE
            )
        }
        processPostWrite(saved)
        return responseAssembler.toResponse(saved, categorisation)
    }

    @Transactional
    suspend fun createImportedTransaction(
        userId: UUID,
        amount: BigDecimal,
        merchantName: String,
        categoryId: UUID?,
        description: String,
        occurredAt: Instant,
        source: String,
        rememberMerchantCategory: Boolean = false,
        preferenceSource: UserMerchantCategoryPreferenceSource? = null,
        currency: String = "MYR",
        fxRate: String? = null
    ): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val sourceCurrency = SupportedCurrency.parse(currency)
        val conversion = FinancialDecimalPolicy.conversion(
            amount,
            sourceCurrency,
            FinancialDecimalPolicy.rateFor(sourceCurrency, fxRate)
        )
        require(source in setOf("statement", "gmail")) { "Imported transaction source must be explicit" }
        val merchant = merchantService.findOrCreate(
            userId,
            merchantName,
            SemanticCallMode.NO_PROVIDER_CALL
        ).merchant
        val categorisation = if (categoryId == null) {
            categoryResolutionService.resolveForMerchant(
                userId,
                merchant,
                SemanticCallMode.NO_PROVIDER_CALL
            )
        } else {
            null
        }
        val merchantId = merchant.id
        categoryId?.let { preferenceService.requireCategory(it) }
        val finalCategoryId = categoryId ?: categorisation?.categoryId?.takeIf {
            categorisation.isAutomaticCategory()
        }
        val transaction = Transaction(
            userId = userId,
            amount = conversion.amount,
            currency = conversion.currency.name,
            amountMyr = conversion.amountMyr,
            fxRate = conversion.fxRate,
            merchantId = merchantId,
            categoryId = finalCategoryId,
            description = description,
            occurredAt = occurredAt,
            source = source
        )
        deletionGuard.ensureActiveSuspend(userId)
        val saved = transactionRepository.save(transaction)
        if (rememberMerchantCategory && merchant.id != null && finalCategoryId != null) {
            preferenceService.upsert(
                userId = userId,
                merchantId = merchant.id,
                categoryId = finalCategoryId,
                source = requireNotNull(preferenceSource) {
                    "A source is required when remembering an imported merchant category"
                }
            )
        }
        processPostWrite(saved)
        return responseAssembler.toResponse(saved, categorisation)
    }

    @Transactional
    suspend fun createReceiptTransaction(
        userId: UUID,
        amount: String,
        currency: String,
        merchantName: String?,
        categoryId: UUID?,
        description: String?,
        occurredAt: Instant,
        fxRate: String?,
        rememberMerchantCategory: Boolean
    ): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        categoryId?.let { preferenceService.requireCategory(it) }
        val merchantLookup = merchantName?.let {
            merchantService.findOrCreate(
                userId,
                it,
                if (categoryId == null) {
                    SemanticCallMode.INTERACTIVE
                } else {
                    SemanticCallMode.NO_PROVIDER_CALL
                }
            )
        }
        val merchant = merchantLookup?.merchant
        val categorisation = merchant?.takeIf { categoryId == null }?.let {
            merchantLookup.semanticCategorisation
                ?: categoryResolutionService.resolveForMerchant(
                    userId,
                    it,
                    SemanticCallMode.INTERACTIVE
                )
        }
        val finalCategoryId = categoryId ?: categorisation?.categoryId?.takeIf {
            categorisation.isAutomaticCategory()
        }
        val conversion = FinancialDecimalPolicy.conversion(amount, currency, fxRate)

        deletionGuard.ensureActiveSuspend(userId)
        val saved = transactionRepository.save(
            Transaction(
                userId = userId,
                amount = conversion.amount,
                currency = conversion.currency.name,
                amountMyr = conversion.amountMyr,
                fxRate = conversion.fxRate,
                merchantId = merchant?.id,
                categoryId = finalCategoryId,
                description = description,
                occurredAt = occurredAt,
                source = "receipt"
            )
        )

        if (rememberMerchantCategory && merchant?.id != null && finalCategoryId != null) {
            preferenceService.upsert(
                userId = userId,
                merchantId = merchant.id,
                categoryId = finalCategoryId,
                source = UserMerchantCategoryPreferenceSource.RECEIPT_REVIEW
            )
        }
        processPostWrite(saved)
        return responseAssembler.toResponse(saved, categorisation)
    }

    suspend fun getTransactionForSourceReference(
        userId: UUID,
        transactionId: UUID,
        occurredAt: Instant
    ): TransactionResponse {
        val transaction = transactionRepository.findByIdAndOccurredAtAndUserId(transactionId, occurredAt, userId)
            ?: throw TransactionNotFoundException("Transaction not found or access denied")
        return responseAssembler.toResponse(transaction)
    }

    @Transactional
    suspend fun updateTransaction(userId: UUID, transactionId: UUID, request: UpdateTransactionRequest): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val existing = transactionMutationRepository.findForUpdate(transactionId, userId).awaitSingleOrNull()
            ?: run {
                if (transactionRepository.findByIdAndUserId(transactionId, userId) != null) {
                    throw StaleTransactionException()
                }
                throw TransactionNotFoundException("Transaction not found or access denied")
            }
        val expectedVersion = requireNotNull(request.expectedVersion) { "Expected version is required" }
        if (existing.version != expectedVersion) throw StaleTransactionException()

        val rateDateChanged = request.occurredAt?.let { date ->
            date.atZone(reportingPeriodPolicy.zoneId).toLocalDate() !=
                existing.occurredAt.atZone(reportingPeriodPolicy.zoneId).toLocalDate()
        } == true
        val changesFinancialValue = request.amount != null || request.currency != null ||
            request.fxRate != null || rateDateChanged
        val conversion = if (changesFinancialValue) {
            val amount = request.amount?.let(FinancialDecimalPolicy::parseAmount)
                ?: FinancialDecimalPolicy.validateAmount(existing.amount)
            val currency = request.currency?.let(SupportedCurrency::parse)
                ?: SupportedCurrency.parse(existing.currency)
            val currencyChanged = currency.name != existing.currency
            val rate = when {
                currency == SupportedCurrency.MYR -> FinancialDecimalPolicy.rateFor(currency, request.fxRate)
                (currencyChanged || rateDateChanged) && request.fxRate == null -> throw FinancialValidationException(
                    "fxRate",
                    "Enter the historical exchange rate when changing currency or transaction date"
                )
                request.fxRate != null -> FinancialDecimalPolicy.parseFxRate(request.fxRate)
                else -> FinancialDecimalPolicy.validateFxRate(existing.fxRate)
            }
            FinancialDecimalPolicy.conversion(amount, currency, rate)
        } else {
            null
        }

        request.categoryId?.let { preferenceService.requireCategory(it) }
        val newCategoryId = request.categoryId ?: existing.categoryId

        val updated = existing.copy(
            amount = conversion?.amount ?: existing.amount,
            currency = conversion?.currency?.name ?: existing.currency,
            amountMyr = conversion?.amountMyr ?: existing.amountMyr,
            fxRate = conversion?.fxRate ?: existing.fxRate,
            categoryId = newCategoryId,
            description = request.description ?: existing.description,
            occurredAt = request.occurredAt ?: existing.occurredAt
        )

        deletionGuard.ensureActiveSuspend(userId)
        val saved = if (updated.occurredAt != existing.occurredAt) {
            transactionMutationRepository.moveOccurredAt(existing, updated, expectedVersion)
        } else {
            transactionMutationRepository.update(existing, updated, expectedVersion).awaitSingleOrNull()
        } ?: throw StaleTransactionException()
        if (request.rememberMerchantCategory && existing.merchantId != null) {
            val categoryId = newCategoryId
                ?: throw InvalidTransactionException("Choose a category before saving a merchant preference")
            preferenceService.upsert(
                userId = userId,
                merchantId = existing.merchantId,
                categoryId = categoryId,
                source = UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT
            )
        }
        return responseAssembler.toResponse(saved)
    }

    @Transactional
    suspend fun deleteTransaction(userId: UUID, transactionId: UUID, expectedVersion: Long) {
        deletionGuard.ensureActiveSuspend(userId)
        val existing = transactionMutationRepository.findForUpdate(transactionId, userId).awaitSingleOrNull()
            ?: return
        if (existing.version != expectedVersion) throw StaleTransactionException()
        transactionProvenanceRepository.transitionToDeleted(existing)
        val deleted = transactionMutationRepository.delete(existing, expectedVersion).awaitSingle()
        if (deleted != 1L) throw StaleTransactionException()
    }

    suspend fun getMonthlySummary(userId: UUID, year: Int, month: Int): MonthlySummaryResponse {
        val period = reportingPeriodPolicy.month(year, month)
        val total = transactionSummaryRepository.total(userId, period.from, period.to).awaitSingle()
        if (total.transactionCount == 0L) {
            return MonthlySummaryResponse(
                totalSpend = "0.0000",
                paidOut = "0.0000",
                transactionCount = 0,
                byCategory = emptyList()
            )
        }

        val totalSpend = total.total.setScale(FinancialDecimalPolicy.AMOUNT_SCALE, FinancialDecimalPolicy.ROUNDING_MODE)
        val byCategory = transactionSummaryRepository.categoryTotals(userId, period.from, period.to)
            .map { aggregate ->
                CategorySummary(
                    categoryId = aggregate.categoryId,
                    categoryName = aggregate.categoryName,
                    categoryIcon = aggregate.categoryIcon,
                    categoryColor = aggregate.categoryColor,
                    total = aggregate.total.setScale(
                        FinancialDecimalPolicy.AMOUNT_SCALE,
                        FinancialDecimalPolicy.ROUNDING_MODE
                    ).toPlainString(),
                    count = aggregate.transactionCount.toInt(),
                    percentage = FinancialDecimalPolicy.percentageOf(aggregate.total, totalSpend).toPlainString()
                )
            }
            .collectList()
            .awaitSingle()

        return MonthlySummaryResponse(
            totalSpend = totalSpend.toPlainString(),
            paidOut = total.paidOut.setScale(FinancialDecimalPolicy.AMOUNT_SCALE, FinancialDecimalPolicy.ROUNDING_MODE).toPlainString(),
            transactionCount = total.transactionCount.toInt(),
            byCategory = byCategory
        )
    }

    private suspend fun processPostWrite(transaction: Transaction) {
        postWriteProcessors.forEach { it.process(transaction) }
    }
}

class TransactionNotFoundException(message: String) : RuntimeException(message)
class InvalidTransactionException(message: String) : RuntimeException(message)
class StaleTransactionException : RuntimeException("Transaction was changed by another operation")
