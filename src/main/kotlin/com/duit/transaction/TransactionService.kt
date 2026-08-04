package com.duit.transaction

import com.duit.category.CategoryRepository
import com.duit.category.toResponse
import com.duit.anomaly.AnomalyDetectionService
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantRepository
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.userFacingMessage
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.UUID
import com.duit.privacy.DeletionGuard

@Service
class TransactionService(
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val merchantService: MerchantService,
    private val merchantRepository: MerchantRepository,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val preferenceService: UserMerchantCategoryPreferenceService,
    private val anomalyDetectionService: AnomalyDetectionService,
    private val deletionGuard: DeletionGuard
) {
    private val moneyScale = 4
    private val rateScale = 6
    private val roundingMode = RoundingMode.HALF_UP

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

        val responseList = resultTransactions.map { it.toResponse() }
        
        val lastItem = resultTransactions.lastOrNull()
        return TransactionPageResponse(
            transactions = responseList,
            nextCursor = lastItem?.occurredAt?.toString(),
            nextCursorId = lastItem?.id?.toString(),
            hasMore = hasMore
        )
    }

    suspend fun getTransaction(userId: UUID, transactionId: UUID): TransactionResponse {
        val transaction = transactionRepository.findByIdAndUserId(transactionId, userId)
            ?: throw TransactionNotFoundException("Transaction not found or access denied")
        return transaction.toResponse()
    }

    @Transactional
    suspend fun createTransaction(userId: UUID, request: CreateTransactionRequest): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val fxRate = when {
            request.currency == "MYR" -> BigDecimal.ONE.setScale(rateScale, roundingMode)
            request.fxRate != null -> request.fxRate.setScale(rateScale, roundingMode)
            else -> throw InvalidTransactionException("Exchange rate (fxRate) is required for non-MYR currencies")
        }

        val amount = request.amount.setScale(moneyScale, roundingMode)
        val amountMyr = amount.multiply(fxRate).setScale(moneyScale, roundingMode)

        request.categoryId?.let { preferenceService.requireCategory(it) }
        val merchantLookup = request.merchantName?.let {
            merchantService.findOrCreate(
                userId,
                it,
                if (request.categoryId == null) {
                    SemanticCallMode.INTERACTIVE
                } else {
                    SemanticCallMode.NO_PROVIDER_CALL
                }
            )
        }
        val merchant = merchantLookup?.merchant
        val categorisation = merchant?.takeIf { request.categoryId == null }?.let {
            merchantLookup.semanticCategorisation
                ?: categoryResolutionService.resolveForMerchant(
                    userId,
                    it,
                    SemanticCallMode.INTERACTIVE
                )
        }
        val merchantId = merchant?.id
        
        // Use categorisation if categoryId is not provided
        val finalCategoryId = request.categoryId ?: categorisation?.categoryId?.takeIf {
            categorisation.isAutomaticCategory()
        }

        val transaction = Transaction(
            userId = userId,
            amount = amount,
            currency = request.currency,
            amountMyr = amountMyr,
            fxRate = fxRate,
            merchantId = merchantId,
            categoryId = finalCategoryId,
            description = request.description,
            occurredAt = request.occurredAt,
            source = "manual"
        )

        deletionGuard.ensureActiveSuspend(userId)
        val saved = transactionRepository.save(transaction)
        if (request.rememberMerchantCategory && merchant?.id != null && finalCategoryId != null) {
            preferenceService.upsert(
                userId = userId,
                merchantId = merchant.id,
                categoryId = finalCategoryId,
                source = UserMerchantCategoryPreferenceSource.TRANSACTION_CREATE
            )
        }
        anomalyDetectionService.processTransaction(saved)
        return saved.toResponse(categorisation)
    }

    @Transactional
    suspend fun createImportedTransaction(
        userId: UUID,
        amount: BigDecimal,
        merchantName: String,
        categoryId: UUID?,
        description: String,
        occurredAt: Instant,
        rememberMerchantCategory: Boolean = false,
        preferenceSource: UserMerchantCategoryPreferenceSource? = null
    ): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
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
        val normalizedAmount = amount.setScale(moneyScale, roundingMode)
        val transaction = Transaction(
            userId = userId,
            amount = normalizedAmount,
            currency = "MYR",
            amountMyr = normalizedAmount,
            fxRate = BigDecimal.ONE.setScale(rateScale, roundingMode),
            merchantId = merchantId,
            categoryId = finalCategoryId,
            description = description,
            occurredAt = occurredAt,
            source = "import"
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
        anomalyDetectionService.processTransaction(saved)
        return saved.toResponse(categorisation)
    }

    @Transactional
    suspend fun updateTransaction(userId: UUID, transactionId: UUID, request: UpdateTransactionRequest): TransactionResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val existing = transactionRepository.findByIdAndUserId(transactionId, userId)
            ?: throw TransactionNotFoundException("Transaction not found or access denied")

        val newAmount = request.amount ?: existing.amount
        val newCurrency = request.currency ?: existing.currency
        val newFxRate = if (newCurrency == "MYR") {
            BigDecimal.ONE.setScale(rateScale, roundingMode)
        } else {
            request.fxRate ?: existing.fxRate
        }
        
        val amountMyr = newAmount.multiply(newFxRate).setScale(moneyScale, roundingMode)

        request.categoryId?.let { preferenceService.requireCategory(it) }
        val newCategoryId = request.categoryId ?: existing.categoryId

        val updated = existing.copy(
            amount = newAmount.setScale(moneyScale, roundingMode),
            currency = newCurrency,
            amountMyr = amountMyr,
            fxRate = newFxRate.setScale(rateScale, roundingMode),
            categoryId = newCategoryId,
            description = request.description ?: existing.description,
            occurredAt = request.occurredAt ?: existing.occurredAt
        )

        deletionGuard.ensureActiveSuspend(userId)
        val saved = transactionRepository.save(updated)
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
        return saved.toResponse()
    }

    @Transactional
    suspend fun deleteTransaction(userId: UUID, transactionId: UUID) {
        val existing = transactionRepository.findByIdAndUserId(transactionId, userId)
            ?: throw TransactionNotFoundException("Transaction not found or access denied")
        transactionRepository.delete(existing)
    }

    suspend fun getMonthlySummary(userId: UUID, year: Int, month: Int): MonthlySummaryResponse {
        val yearMonth = YearMonth.of(year, month)
        val from = yearMonth.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val to = yearMonth.plusMonths(1).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC)

        val transactions = transactionRepository.findByUserIdInRange(userId, from, to).toList()
        if (transactions.isEmpty()) {
            return MonthlySummaryResponse(
                totalSpend = "0.0000",
                transactionCount = 0,
                byCategory = emptyList()
            )
        }

        val totalSpend = transactions.sumOf { it.amountMyr }.setScale(moneyScale, roundingMode)
        val categories = categoryRepository.findAll().toList().associateBy { it.id }

        val byCategory = transactions.groupBy { it.categoryId }
            .map { (catId, txs) ->
                val category = categories[catId]
                val catTotal = txs.sumOf { it.amountMyr }.setScale(moneyScale, roundingMode)
                val percentage = if (totalSpend > BigDecimal.ZERO) {
                    catTotal.divide(totalSpend, 4, roundingMode).multiply(BigDecimal("100")).toDouble()
                } else 0.0

                CategorySummary(
                    categoryId = catId,
                    categoryName = category?.name ?: "Other",
                    categoryIcon = category?.icon,
                    categoryColor = category?.color,
                    total = catTotal.toPlainString(),
                    count = txs.size,
                    percentage = percentage
                )
            }
            .sortedByDescending { it.total.toBigDecimal() }

        return MonthlySummaryResponse(
            totalSpend = totalSpend.toPlainString(),
            transactionCount = transactions.size,
            byCategory = byCategory
        )
    }

    private suspend fun Transaction.toResponse(categorisation: com.duit.merchant.CategorisationResult? = null): TransactionResponse {
        val category = categoryId?.let { categoryRepository.findById(it) }
        val merchantNameStr = merchantId?.let { merchantRepository.findById(it)?.name }

        return TransactionResponse(
            id = id ?: error("Transaction ID must not be null after save"),
            userId = userId,
            amount = amount.toPlainString(),
            currency = currency,
            amountMyr = amountMyr.toPlainString(),
            fxRate = fxRate.toPlainString(),
            merchantId = merchantId,
            merchantName = merchantNameStr,
            categoryId = categoryId,
            categoryName = category?.name,
            categoryIcon = category?.icon,
            categoryColor = category?.color,
            description = description,
            source = source,
            occurredAt = occurredAt,
            createdAt = createdAt,
            suggestedCategoryId = categorisation?.categoryId,
            suggestedCategoryName = categorisation?.categoryId?.let { categoryRepository.findById(it)?.name },
            similarityScore = categorisation?.similarityScore,
            categorisationConfidence = categorisation?.confidence?.name,
            categorisationMessage = categorisation?.userFacingMessage()
        )
    }
}

class TransactionNotFoundException(message: String) : RuntimeException(message)
class InvalidTransactionException(message: String) : RuntimeException(message)
