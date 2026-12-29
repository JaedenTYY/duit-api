package com.duit.transaction

import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.category.CategoryService
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantService
import io.mockk.every
import io.mockk.coVerify
import kotlinx.coroutines.flow.flowOf
import reactor.core.publisher.Flux
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class TransactionResponseAssemblerTest {
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val assembler = TransactionResponseAssembler(
        CategoryService(categoryRepository), merchantService, mockk { every { personalAmounts(any()) } returns Mono.just(emptyMap()) }
    )

    @Test
    fun `shared assembler gives equivalent overlapping fields for manual and receipt transactions`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        coEvery { categoryRepository.findById(categoryId) } returns Category(
            id = categoryId,
            name = "Food & Dining",
            icon = null,
            color = "#2563eb"
        )
        coEvery { merchantService.findById(merchantId) } returns Merchant(
            id = merchantId,
            name = "Kedai Makan",
            canonical = "kedaimakan",
            categoryId = categoryId
        )

        val manual = assembler.toResponse(transaction(userId, merchantId, categoryId, "manual"))
        val receipt = assembler.toResponse(transaction(userId, merchantId, categoryId, "receipt"))

        assertEquals(manual.amount, receipt.amount)
        assertEquals(manual.currency, receipt.currency)
        assertEquals(manual.amountMyr, receipt.amountMyr)
        assertEquals(manual.fxRate, receipt.fxRate)
        assertEquals(manual.merchantId, receipt.merchantId)
        assertEquals(manual.merchantName, receipt.merchantName)
        assertEquals(manual.categoryId, receipt.categoryId)
        assertEquals(manual.categoryName, receipt.categoryName)
        assertEquals(manual.categoryColor, receipt.categoryColor)
        assertEquals("manual", manual.source)
        assertEquals("receipt", receipt.source)
        assertEquals(manual.occurredAt, receipt.occurredAt)
        assertEquals(manual.version, receipt.version)
    }

    @Test
    fun `batch keeps input order and missing related rows remain null`() = runBlocking {
        val user = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        every { categoryRepository.findAllById(setOf(categoryId)) } returns flowOf()
        every { merchantService.findByIds(setOf(merchantId)) } returns Flux.empty()
        val first = transaction(user, merchantId, categoryId, "manual")
        val second = first.copy(id = UUID.randomUUID(), categoryId = null, merchantId = null)
        val responses = assembler.toResponses(listOf(second, first, first))
        assertEquals(listOf(second.id, first.id, first.id), responses.map { it.id })
        assertEquals(listOf(null, null, null), responses.map { it.categoryName })
        assertEquals(listOf(null, null, null), responses.map { it.merchantName })
        assertEquals(categoryId, responses[1].categoryId)
        assertEquals(merchantId, responses[1].merchantId)
        coVerify(exactly = 0) { categoryRepository.findById(any()) }
        coVerify(exactly = 0) { merchantService.findById(any()) }
    }

    private fun transaction(
        userId: UUID,
        merchantId: UUID,
        categoryId: UUID,
        source: String
    ) = Transaction(
        id = UUID.fromString("11111111-1111-4111-8111-111111111111"),
        userId = userId,
        amount = BigDecimal("12.3400"),
        currency = "MYR",
        amountMyr = BigDecimal("12.3400"),
        fxRate = BigDecimal("1.000000"),
        merchantId = merchantId,
        categoryId = categoryId,
        description = "shared response",
        source = source,
        occurredAt = Instant.parse("2026-08-11T00:00:00Z"),
        version = 3,
        createdAt = Instant.parse("2026-08-11T00:00:01Z")
    )
}
