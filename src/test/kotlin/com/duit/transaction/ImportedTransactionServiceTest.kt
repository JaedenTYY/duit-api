package com.duit.transaction

import com.duit.anomaly.AnomalyDetectionService
import com.duit.anomaly.AnomalyProcessingResult
import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.CategorisationResult
import com.duit.merchant.ConfidenceLevel
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantCategorisationService
import com.duit.merchant.MerchantRepository
import com.duit.merchant.MerchantService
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
    private val categoryRepository = mockk<CategoryRepository>()
    private val merchantService = mockk<MerchantService>()
    private val merchantRepository = mockk<MerchantRepository>()
    private val categorisationService = mockk<MerchantCategorisationService>()
    private val anomalyDetectionService = mockk<AnomalyDetectionService>()
    private val service = TransactionService(
        transactionRepository,
        categoryRepository,
        merchantService,
        merchantRepository,
        categorisationService,
        anomalyDetectionService
    )

    @Test
    fun `imported transaction triggers categorisation and anomaly scoring`() = runBlocking {
        val userId = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchant = Merchant(merchantId, "ZUS Coffee", "zuscoffee", categoryId)
        val category = Category(categoryId, "Food & Dining", null, null)
        coEvery { categorisationService.categorise("ZUS Coffee") } returns CategorisationResult(
            merchantId,
            "ZUS Coffee",
            categoryId,
            0.91,
            ConfidenceLevel.HIGH
        )
        coEvery { merchantService.findOrCreate("ZUS Coffee") } returns merchant
        coEvery { transactionRepository.save(any()) } answers {
            firstArg<Transaction>().copy(id = transactionId)
        }
        every { anomalyDetectionService.processTransaction(any()) } returns
            Mono.just(mockk<AnomalyProcessingResult>())
        coEvery { categoryRepository.findById(categoryId) } returns category
        coEvery { merchantRepository.findById(merchantId) } returns merchant

        val response = service.createImportedTransaction(
            userId = userId,
            amount = BigDecimal("13.90"),
            merchantName = "ZUS Coffee",
            categoryId = null,
            description = "DUITNOW QR ZUS COFFEE",
            occurredAt = Instant.parse("2026-07-02T04:00:00Z")
        )

        assertEquals("import", response.source)
        assertEquals("13.9000", response.amount)
        assertEquals(categoryId, response.categoryId)
        coVerify(exactly = 1) { categorisationService.categorise("ZUS Coffee") }
        coVerify(exactly = 1) { transactionRepository.save(match { it.source == "import" }) }
        io.mockk.verify(exactly = 1) {
            anomalyDetectionService.processTransaction(match { it.id == transactionId })
        }
    }
}
