package com.duit.transaction

import com.duit.anomaly.AnomalyDetectionService
import com.duit.anomaly.AnomalyProcessingResult
import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.CategorisationResult
import com.duit.merchant.CategorisationSource
import com.duit.merchant.ConfidenceLevel
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.MerchantRepository
import com.duit.merchant.MerchantService
import com.duit.merchant.MerchantLookupResult
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.UserMerchantCategoryPreferenceService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class ImportedTransactionServiceTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val transactionSummaryRepository = mockk<TransactionSummaryRepository>()
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val merchantRepository = mockk<MerchantRepository>()
    private val categoryResolutionService = mockk<MerchantCategoryResolutionService>()
    private val preferenceService = mockk<UserMerchantCategoryPreferenceService>()
    private val anomalyDetectionService = mockk<AnomalyDetectionService>()
    private val service = TransactionService(
        transactionRepository = transactionRepository,
        transactionMutationRepository = mockk(),
        transactionProvenanceRepository = mockk(),
        transactionSummaryRepository = transactionSummaryRepository,
        categoryRepository = categoryRepository,
        merchantService = merchantService,
        merchantRepository = merchantRepository,
        categoryResolutionService = categoryResolutionService,
        preferenceService = preferenceService,
        anomalyDetectionService = anomalyDetectionService,
        deletionGuard = mockk(relaxed = true),
        reportingPeriodPolicy = com.duit.financial.ReportingPeriodPolicy(),
        manualTransactionCommandPolicy = com.duit.integrity.ManualTransactionCommandPolicy(
            com.duit.merchant.MerchantCanonicalizer()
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
        coEvery { anomalyDetectionService.processTransaction(any()) } returns mockk<AnomalyProcessingResult>()
        coEvery { categoryRepository.findById(categoryId) } returns category
        coEvery { merchantRepository.findById(merchantId) } returns merchant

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
            anomalyDetectionService.processTransaction(match { it.id == transactionId })
        }
        coVerify(exactly = 0) { preferenceService.upsert(any(), any(), any(), any()) }
    }
}
