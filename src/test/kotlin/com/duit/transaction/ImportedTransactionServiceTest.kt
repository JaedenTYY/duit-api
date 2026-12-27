package com.duit.transaction

import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.CategorisationResult
import com.duit.merchant.CategorisationSource
import com.duit.merchant.ConfidenceLevel
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantLookupResult
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.UserMerchantCategoryPreferenceService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class ImportedTransactionServiceTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val transactionSummaryRepository = mockk<TransactionSummaryRepository>()
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val categoryResolutionService = mockk<MerchantCategoryResolutionService>()
    private val preferenceService = mockk<UserMerchantCategoryPreferenceService>()
    private val postWriteProcessor = mockk<TransactionPostWriteProcessor>()
    private val service = TransactionService(
        transactionRepository = transactionRepository,
        transactionMutationRepository = mockk(),
        transactionProvenanceRepository = mockk(),
        transactionSummaryRepository = transactionSummaryRepository,
        merchantService = merchantService,
        categoryResolutionService = categoryResolutionService,
        preferenceService = preferenceService,
        postWriteProcessors = listOf(postWriteProcessor),
        deletionGuard = mockk(relaxed = true),
        reportingPeriodPolicy = com.duit.financial.ReportingPeriodPolicy(),
        manualTransactionCommandPolicy = ManualTransactionCommandPolicy(
            com.duit.merchant.MerchantCanonicalizer()
        ),
        responseAssembler = TransactionResponseAssembler(
            com.duit.category.CategoryService(categoryRepository),
            merchantService,
            mockk { every { personalAmounts(any()) } returns Mono.just(emptyMap()) }
        )
    )

    @Test
    fun `imported transaction triggers categorisation and anomaly scoring`() = runBlocking {
        val userId = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "ZUS Coffee", "zuscoffee", categoryId)
        val category = Category(categoryId, "Food & Dining", null, null)
        coEvery {
            categoryResolutionService.resolveForMerchant(
                userId,
                merchant,
                SemanticCallMode.NO_PROVIDER_CALL
            )
        } returns CategorisationResult(
            merchantId = merchantId,
            merchantName = "ZUS Coffee",
            categoryId = categoryId,
            source = CategorisationSource.SEMANTIC_SIMILARITY,
            personalised = false,
            similarityScore = 0.91,
            confidence = ConfidenceLevel.HIGH
        )
        coEvery {
            merchantService.findOrCreate(
                userId,
                "ZUS Coffee",
                SemanticCallMode.NO_PROVIDER_CALL
            )
        } returns MerchantLookupResult(merchant)
        coEvery { transactionRepository.save(any()) } answers {
            firstArg<Transaction>().copy(id = transactionId)
        }
        coEvery { postWriteProcessor.process(any()) } returns Unit
        coEvery { categoryRepository.findById(categoryId) } returns category
        coEvery { merchantService.findById(merchantId) } returns merchant

        val response = service.createImportedTransaction(
            userId = userId,
            amount = BigDecimal("13.90"),
            merchantName = "ZUS Coffee",
            categoryId = null,
            description = "DUITNOW QR ZUS COFFEE",
            occurredAt = Instant.parse("2026-07-02T04:00:00Z"),
            source = "statement"
        )

        assertEquals("statement", response.source)
        assertEquals("13.9000", response.amount)
        assertEquals(categoryId, response.categoryId)
        coVerify(exactly = 1) {
            categoryResolutionService.resolveForMerchant(
                userId,
                merchant,
                SemanticCallMode.NO_PROVIDER_CALL
            )
        }
        coVerify(exactly = 1) { transactionRepository.save(match { it.source == "statement" }) }
        coVerify(exactly = 1) {
            postWriteProcessor.process(match { it.id == transactionId })
        }
        coVerify(exactly = 0) { preferenceService.upsert(any(), any(), any(), any()) }
    }
    @Test
    fun `imported debits preserve exact supplied historical rates for all five currencies`() = runBlocking {
        val user = UUID.randomUUID()
        val merchant = Merchant(UUID.randomUUID(), "Synthetic shop", "synthetic shop", null)
        val category = UUID.randomUUID()
        coEvery { merchantService.findOrCreate(user, merchant.name, SemanticCallMode.NO_PROVIDER_CALL) } returns MerchantLookupResult(merchant)
        coEvery { transactionRepository.save(any()) } answers { firstArg<Transaction>().copy(id = UUID.randomUUID()) }
        coEvery { postWriteProcessor.process(any()) } returns Unit
        coEvery { preferenceService.requireCategory(category) } returns Unit
        coEvery { categoryRepository.findById(category) } returns null
        coEvery { merchantService.findById(merchant.id!!) } returns merchant

        val cases = listOf(
            Triple("MYR", null, "10.0000"),
            Triple("SGD", "3.21", "32.1000"),
            Triple("IDR", "0.000270", "0.0027"),
            Triple("USD", "4.462", "44.6200"),
            Triple("THB", "0.1263", "1.2630")
        )
        for ((index, case) in cases.withIndex()) {
            val (currency, rate, expected) = case
            val timestamp = Instant.parse("2026-07-02T04:00:00Z").plusSeconds(86_400L * index)
            val response = service.createImportedTransaction(
                user, BigDecimal("10"), merchant.name, category, "Synthetic fixture",
                timestamp, if (index % 2 == 0) "gmail" else "statement",
                currency = currency, fxRate = rate
            )
            assertEquals(currency, response.currency)
            assertEquals("10.0000", response.amount)
            assertEquals(expected, response.amountMyr)
            assertEquals(timestamp, response.occurredAt)
        }
    }
}
