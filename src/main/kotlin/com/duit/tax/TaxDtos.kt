package com.duit.tax

import com.duit.transaction.TransactionResponse

data class TaxSummaryResponse(
    val year: Int,
    val totalBusinessExpenses: String,
    val totalPersonalExpenses: String,
    val businessDeductionsByCategory: List<TaxCategorySummary>,
    val recentBusinessTransactions: List<TransactionResponse>
)

data class TaxCategorySummary(
    val categoryName: String,
    val categoryIcon: String?,
    val totalAmount: String,
    val transactionCount: Int
)
