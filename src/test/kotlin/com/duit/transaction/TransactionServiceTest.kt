package com.duit.transaction

import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantRepository
import com.duit.merchant.MerchantService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class TransactionServiceTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val merchantRepository = mockk<MerchantRepository>()
    private val service = TransactionService(
        transactionRepository,
        categoryRepository,
        merchantService,
        merchantRepository
    )

    @Test
    fun `filtered transaction page resolves merchant by merchant id`() = runBlocking {
        val userId = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val occurredAt = Instant.parse("2026-07-07T08:00:00Z")

        every {
            transactionRepository.findByUserIdAndCategoryFirstPage(userId, categoryId, 21)
        } returns flowOf(
            Transaction(
                id = transactionId,
                userId = userId,
                amount = BigDecimal("12.3400"),
                currency = "MYR",
                amountMyr = BigDecimal("12.3400"),
                fxRate = BigDecimal("1.000000"),
                merchantId = merchantId,
                categoryId = categoryId,
                description = "Lunch",
                occurredAt = occurredAt
            )
        )
        coEvery { categoryRepository.findById(categoryId) } returns Category(
            id = categoryId,
            name = "Food & Dining",
            icon = "food",
            color = "#FF5733"
        )
        coEvery { merchantRepository.findById(merchantId) } returns Merchant(
            id = merchantId,
            name = "Kedai Makan",
            canonical = "kedaimakan"
        )

        val page = service.getTransactions(
            userId = userId,
            limit = 20,
            cursor = null,
            cursorId = null,
            categoryId = categoryId
        )

        assertEquals(1, page.transactions.size)
        assertEquals("Kedai Makan", page.transactions.single().merchantName)
        assertEquals("Food & Dining", page.transactions.single().categoryName)
        assertEquals(occurredAt.toString(), page.nextCursor)
        assertEquals(transactionId.toString(), page.nextCursorId)
    }
}
