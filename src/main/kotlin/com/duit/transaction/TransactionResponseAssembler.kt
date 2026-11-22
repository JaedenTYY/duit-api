package com.duit.transaction

import com.duit.category.Category
import com.duit.category.CategoryService
import com.duit.merchant.CategorisationResult
import com.duit.merchant.MerchantService
import com.duit.merchant.userFacingMessage
import org.springframework.stereotype.Component
import kotlinx.coroutines.reactor.awaitSingle

@Component
class TransactionResponseAssembler(
    private val categoryService: CategoryService,
    private val merchantService: MerchantService
) {
    suspend fun toResponses(transactions: List<Transaction>): List<TransactionResponse> {
        val categories = categoryService.findByIds(transactions.mapNotNull { it.categoryId }.toSet())
            .collectList().awaitSingle().associateBy { it.id }
        val merchants = merchantService.findByIds(transactions.mapNotNull { it.merchantId }.toSet())
            .collectList().awaitSingle().associateBy { it.id }
        return transactions.map { transaction ->
            assemble(transaction, categories[transaction.categoryId], merchants[transaction.merchantId]?.name)
        }
    }

    suspend fun toResponse(
        transaction: Transaction,
        categorisation: CategorisationResult? = null
    ): TransactionResponse {
        val category = transaction.categoryId?.let { categoryService.findById(it) }
        val merchantName = transaction.merchantId?.let { merchantService.findById(it)?.name }

        val suggestedCategoryName = categorisation?.categoryId?.let { categoryService.findById(it)?.name }
        return assemble(transaction, category, merchantName, categorisation, suggestedCategoryName)
    }

    private fun assemble(
        transaction: Transaction,
        category: Category?,
        merchantName: String?,
        categorisation: CategorisationResult? = null,
        suggestedCategoryName: String? = null
    ): TransactionResponse = TransactionResponse(
        id = transaction.id ?: error("Transaction ID must not be null after save"),
        userId = transaction.userId,
        amount = transaction.amount.toPlainString(),
        currency = transaction.currency,
        amountMyr = transaction.amountMyr.toPlainString(),
        fxRate = transaction.fxRate.toPlainString(),
        merchantId = transaction.merchantId,
        merchantName = merchantName,
        categoryId = transaction.categoryId,
        categoryName = category?.name,
        categoryIcon = category?.icon,
        categoryColor = category?.color,
        description = transaction.description,
        source = transaction.source,
        occurredAt = transaction.occurredAt,
        version = transaction.version,
        createdAt = transaction.createdAt,
        suggestedCategoryId = categorisation?.categoryId,
        suggestedCategoryName = suggestedCategoryName,
        similarityScore = categorisation?.similarityScore,
        categorisationConfidence = categorisation?.confidence?.name,
        categorisationMessage = categorisation?.userFacingMessage()
    )
}
