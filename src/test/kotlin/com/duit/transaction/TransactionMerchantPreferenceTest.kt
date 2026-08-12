package com.duit.transaction

import com.duit.anomaly.AnomalyDetectionService
import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.MerchantRepository
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantLookupResult
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class TransactionMerchantPreferenceTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val mutationRepository = mockk<TransactionMutationRepository>()
    private val transactionSummaryRepository = mockk<TransactionSummaryRepository>()
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val merchantRepository = mockk<MerchantRepository>()
    private val resolutionService = mockk<MerchantCategoryResolutionService>()
    private val preferenceService = mockk<UserMerchantCategoryPreferenceService>()
    private val anomalyDetectionService = mockk<AnomalyDetectionService>()
    private val service = TransactionService(
        transactionRepository = transactionRepository,
        transactionMutationRepository = mutationRepository,
        transactionProvenanceRepository = mockk(),
        transactionSummaryRepository = transactionSummaryRepository,
        categoryRepository = categoryRepository,
        merchantService = merchantService,
        merchantRepository = merchantRepository,
        categoryResolutionService = resolutionService,
        preferenceService = preferenceService,
        anomalyDetectionService = anomalyDetectionService,
        deletionGuard = mockk(relaxed = true),
        reportingPeriodPolicy = com.duit.financial.ReportingPeriodPolicy(),
        manualTransactionCommandPolicy = com.duit.integrity.ManualTransactionCommandPolicy(
            com.duit.merchant.MerchantCanonicalizer()
        )
    )

    @Test
    fun `explicit transaction category wins over a saved preference and does not create a new preference by default`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val explicitCategoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "Shared Merchant", "sharedmerchant", null)
        val category = Category(explicitCategoryId, "Transport", null, null)
        coEvery { preferenceService.requireCategory(explicitCategoryId) } returns Unit
        coEvery {
            merchantService.findOrCreate(
                userId,
                "Shared Merchant",
                SemanticCallMode.NO_PROVIDER_CALL
            )
        } returns MerchantLookupResult(merchant)
        coEvery { transactionRepository.save(any()) } answers {
            firstArg<Transaction>().copy(id = UUID.randomUUID())
        }
        coEvery { anomalyDetectionService.processTransaction(any()) } returns mockk(relaxed = true)
        coEvery { categoryRepository.findById(explicitCategoryId) } returns category
        coEvery { merchantRepository.findById(merchantId) } returns merchant

        val response = service.createTransaction(
            userId,
            CreateTransactionRequest(
                amount = "20.00",
                currency = "MYR",
                categoryId = explicitCategoryId,
                description = null,
                occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                fxRate = null,
                merchantName = "Shared Merchant"
            )
        )

        assertEquals(explicitCategoryId, response.categoryId)
        coVerify(exactly = 0) { resolutionService.resolveForMerchant(any(), any(), any()) }
        coVerify(exactly = 0) { preferenceService.upsert(any(), any(), any(), any()) }
    }

    @Test
    fun `manual unknown merchant explicitly uses protected interactive semantic creation`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "Unknown Merchant", "unknownmerchant", null)
        val semantic = com.duit.merchant.CategorisationResult.none("Unknown Merchant")
        coEvery {
            merchantService.findOrCreate(
                userId,
                "Unknown Merchant",
                SemanticCallMode.INTERACTIVE
            )
        } returns MerchantLookupResult(merchant, semantic)
        coEvery { transactionRepository.save(any()) } answers {
            firstArg<Transaction>().copy(id = UUID.randomUUID())
        }
        coEvery { anomalyDetectionService.processTransaction(any()) } returns mockk(relaxed = true)
        coEvery { merchantRepository.findById(merchantId) } returns merchant

        service.createTransaction(
            userId,
            CreateTransactionRequest(
                amount = "20.00",
                currency = "MYR",
                categoryId = null,
                description = null,
                occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                fxRate = null,
                merchantName = "Unknown Merchant"
            )
        )

        coVerify(exactly = 1) {
            merchantService.findOrCreate(
                userId,
                "Unknown Merchant",
                SemanticCallMode.INTERACTIVE
            )
        }
        coVerify(exactly = 0) { resolutionService.resolveForMerchant(any(), any(), any()) }
    }

    @Test
    fun `one off transaction category edit does not mutate the global merchant or create a preference`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val originalCategoryId = UUID.randomUUID()
        val correctedCategoryId = UUID.randomUUID()
        val transaction = transaction(userId, merchantId, originalCategoryId)
        val merchant = Merchant(merchantId, "Shared Merchant", "sharedmerchant", originalCategoryId)
        val category = Category(correctedCategoryId, "Transport", null, null)
        every { mutationRepository.findForUpdate(transaction.id!!, userId) } returns reactor.core.publisher.Mono.just(transaction)
        coEvery { preferenceService.requireCategory(correctedCategoryId) } returns Unit
        every { mutationRepository.update(transaction, any(), transaction.version) } answers {
            reactor.core.publisher.Mono.just(arg<Transaction>(1).copy(version = transaction.version + 1))
        }
        coEvery { categoryRepository.findById(correctedCategoryId) } returns category
        coEvery { merchantRepository.findById(merchantId) } returns merchant

        val response = service.updateTransaction(
            userId,
            transaction.id!!,
            UpdateTransactionRequest(
                expectedVersion = transaction.version,
                categoryId = correctedCategoryId,
                rememberMerchantCategory = false
            )
        )

        assertEquals(correctedCategoryId, response.categoryId)
        coVerify(exactly = 0) { merchantRepository.save(any()) }
        coVerify(exactly = 0) { preferenceService.upsert(any(), any(), any(), any()) }
    }

    @Test
    fun `remembered category edit upserts only the authenticated users preference`() = runBlocking {
        val userId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val originalCategoryId = UUID.randomUUID()
        val correctedCategoryId = UUID.randomUUID()
        val transaction = transaction(userId, merchantId, originalCategoryId)
        val merchant = Merchant(merchantId, "Shared Merchant", "sharedmerchant", originalCategoryId)
        val category = Category(correctedCategoryId, "Transport", null, null)
        every { mutationRepository.findForUpdate(transaction.id!!, userId) } returns reactor.core.publisher.Mono.just(transaction)
        coEvery { preferenceService.requireCategory(correctedCategoryId) } returns Unit
        every { mutationRepository.update(transaction, any(), transaction.version) } answers {
            reactor.core.publisher.Mono.just(arg<Transaction>(1).copy(version = transaction.version + 1))
        }
        coEvery { categoryRepository.findById(correctedCategoryId) } returns category
        coEvery { merchantRepository.findById(merchantId) } returns merchant
        coEvery {
            preferenceService.upsert(
                userId,
                merchantId,
                correctedCategoryId,
                UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT
            )
        } returns mockk(relaxed = true)

        service.updateTransaction(
            userId,
            transaction.id!!,
            UpdateTransactionRequest(
                expectedVersion = transaction.version,
                categoryId = correctedCategoryId,
                rememberMerchantCategory = true
            )
        )

        coVerify(exactly = 1) {
            preferenceService.upsert(
                userId,
                merchantId,
                correctedCategoryId,
                UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT
            )
        }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    private fun transaction(userId: UUID, merchantId: UUID, categoryId: UUID) = Transaction(
        id = UUID.randomUUID(),
        userId = userId,
        amount = BigDecimal("20.0000"),
        currency = "MYR",
        amountMyr = BigDecimal("20.0000"),
        fxRate = BigDecimal.ONE,
        merchantId = merchantId,
        categoryId = categoryId,
        description = null,
        source = "manual",
        occurredAt = Instant.parse("2026-07-01T00:00:00Z")
    )
}
