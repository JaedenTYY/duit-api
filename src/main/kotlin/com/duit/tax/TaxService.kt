package com.duit.tax

import com.duit.category.CategoryRepository
import com.duit.transaction.TransactionRepository
import com.duit.transaction.TransactionService
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

@Service
class TaxService(
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val transactionService: TransactionService
) {

    suspend fun getTaxSummary(userId: UUID, year: Int): TaxSummaryResponse {
        val startOfYear = ZonedDateTime.of(year, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")).toInstant()
        val endOfYear = ZonedDateTime.of(year + 1, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")).toInstant()

        val allTransactions = transactionRepository.findByUserIdInRange(userId, startOfYear, endOfYear).toList()

        var totalBusiness = BigDecimal.ZERO
        var totalPersonal = BigDecimal.ZERO

        val businessByCategory = mutableMapOf<UUID?, CategoryData>()
        val recentBusiness = mutableListOf<com.duit.transaction.Transaction>()

        for (tx in allTransactions) {
            val amountMyr = tx.amountMyr

            if (tx.isBusiness) {
                totalBusiness = totalBusiness.add(amountMyr)
                
                val catData = businessByCategory.getOrPut(tx.categoryId) { CategoryData() }
                catData.total = catData.total.add(amountMyr)
                catData.count++

                if (recentBusiness.size < 10) {
                    recentBusiness.add(tx)
                }
            } else {
                totalPersonal = totalPersonal.add(amountMyr)
            }
        }

        val categorySummaries = businessByCategory.map { (catId, data) ->
            val category = catId?.let { categoryRepository.findById(it) }
            TaxCategorySummary(
                categoryName = category?.name ?: "Uncategorized",
                categoryIcon = category?.icon,
                totalAmount = data.total.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                transactionCount = data.count
            )
        }.sortedByDescending { BigDecimal(it.totalAmount) }

        val mappedRecentBusiness = recentBusiness.map { 
            with(transactionService) { it.toResponse() } 
        }

        return TaxSummaryResponse(
            year = year,
            totalBusinessExpenses = totalBusiness.setScale(2, RoundingMode.HALF_UP).toPlainString(),
            totalPersonalExpenses = totalPersonal.setScale(2, RoundingMode.HALF_UP).toPlainString(),
            businessDeductionsByCategory = categorySummaries,
            recentBusinessTransactions = mappedRecentBusiness
        )
    }

    private class CategoryData {
        var total: BigDecimal = BigDecimal.ZERO
        var count: Int = 0
    }
}
