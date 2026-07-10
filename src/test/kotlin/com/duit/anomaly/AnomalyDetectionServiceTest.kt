package com.duit.anomaly

import com.duit.transaction.Transaction
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class AnomalyDetectionServiceTest {
    private val modelRepository = mockk<AnomalyModelRepository>()
    private val alertRepository = mockk<AnomalyAlertRepository>()
    private val historyRepository = mockk<AnomalyTransactionHistoryRepository>()
    private val extractor = TransactionFeatureExtractor("Asia/Kuala_Lumpur")
    private val scorer = HstInspiredAnomalyScorer(BigDecimal("0.65"), 20)
    private val updater = OnlineAnomalyModelUpdater("Asia/Kuala_Lumpur")
    private val service = AnomalyDetectionService(
        modelRepository,
        alertRepository,
        historyRepository,
        extractor,
        scorer,
        updater
    )

    @Test
    fun `creates alert when established user score exceeds threshold`() = runBlocking {
        val categoryId = UUID.randomUUID()
        val transaction = transaction("100.0000", categoryId, UUID.randomUUID(), "2026-07-09T19:00:00Z")
        every { modelRepository.initializeAndLock(transaction.userId) } returns Mono.just(model(categoryId))
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Food & Dining"))
        every { modelRepository.save(transaction.userId, any()) } returns Mono.empty()
        every { alertRepository.save(transaction.userId, requireNotNull(transaction.id), any()) } answers {
            val scoring = thirdArg<AnomalyScoringResult>()
            Mono.just(alert(transaction, scoring))
        }

        val result = service.processTransaction(transaction)

        assertTrue(result.scoring.isAnomaly)
        assertNotNull(result.alert)

        verify(exactly = 1) { alertRepository.save(transaction.userId, transaction.id!!, any()) }
    }

    @Test
    fun `does not create alert when score stays below threshold`() = runBlocking {
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val transaction = transaction("20.0000", categoryId, merchantId, "2026-07-09T04:00:00Z")
        every { modelRepository.initializeAndLock(transaction.userId) } returns
            Mono.just(model(categoryId, merchantId))
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(transaction.userId, any()) } returns Mono.empty()

        val result = service.processTransaction(transaction)

        assertFalse(result.scoring.isAnomaly)
        assertNull(result.alert)

        verify(exactly = 0) { alertRepository.save(any(), any(), any()) }
    }

    @Test
    fun `bootstraps existing transaction history before first online score`() = runBlocking {
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val transaction = transaction("100.0000", categoryId, UUID.randomUUID(), "2026-07-09T19:00:00Z")
        val history = (1..20).map { day ->
            transaction("20.0000", categoryId, merchantId, "2026-06-${day.toString().padStart(2, '0')}T04:00:00Z")
                .copy(userId = transaction.userId)
        }
        every { modelRepository.initializeAndLock(transaction.userId) } returns
            Mono.just(OnlineAnomalyModel())
        every {
            historyRepository.findBootstrapHistory(transaction.userId, requireNotNull(transaction.id))
        } returns Flux.fromIterable(history)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Food & Dining"))
        every { modelRepository.save(transaction.userId, any()) } returns Mono.empty()
        every { alertRepository.save(transaction.userId, requireNotNull(transaction.id), any()) } answers {
            val scoring = thirdArg<AnomalyScoringResult>()
            Mono.just(alert(transaction, scoring))
        }

        val result = service.processTransaction(transaction)

        assertFalse(result.scoring.coldStart)
        assertNotNull(result.alert)

        verify(exactly = 1) {
            historyRepository.findBootstrapHistory(transaction.userId, transaction.id!!)
        }
    }

    @Test
    fun `dismiss resolve remains compatible and records feedback once`() = runBlocking {
        val userId = UUID.randomUUID()
        val alertId = UUID.randomUUID()
        val existing = alert(
            transaction("100.0000", UUID.randomUUID(), UUID.randomUUID(), "2026-07-09T19:00:00Z")
                .copy(userId = userId),
            scorer.score(
                HstInspiredAnomalyScorerTestFixture.highRiskFeatures(),
                OnlineAnomalyModel(observationCount = 30)
            )
        ).copy(id = alertId)
        val dismissed = existing.copy(status = AnomalyStatus.dismissed)
        every { alertRepository.findByIdAndUserId(alertId, userId) } returns Mono.just(existing)
        every { alertRepository.resolve(alertId, userId, AnomalyStatus.dismissed) } returns Mono.just(dismissed)
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(OnlineAnomalyModel())
        every { modelRepository.save(userId, any()) } returns Mono.empty()

        val response = service.resolve(userId, alertId, ResolveAnomalyRequest(AnomalyStatus.dismissed))

        assertEquals(AnomalyStatus.dismissed, response.status)

        verify(exactly = 1) {
            modelRepository.save(
                userId,
                match {
                    it.dismissedSignatures[existing.features.feedbackSignature] == 1L
                }
            )
        }
    }

    private fun model(categoryId: UUID, merchantId: UUID? = null) = OnlineAnomalyModel(
        observationCount = 30,
        amountStatistics = RunningStatistics(30, BigDecimal("20.0000"), BigDecimal("725.0000")),
        categoryStatistics = mapOf(
            categoryId.toString() to RunningStatistics(30, BigDecimal("20.0000"), BigDecimal("725.0000"))
        ),
        categoryCounts = mapOf(categoryId.toString() to 30),
        merchantCounts = merchantId?.let { mapOf(it.toString() to 30) } ?: emptyMap(),
        hourCounts = mapOf(12 to 30),
        dayOfWeekCounts = mapOf(4 to 30),
        totalAmount = BigDecimal("600.0000"),
        firstObservedAt = Instant.parse("2026-06-09T19:00:00Z"),
        shortAmountEwma = BigDecimal("20.0000"),
        longAmountEwma = BigDecimal("20.0000")
    )

    private fun alert(transaction: Transaction, scoring: AnomalyScoringResult) = AnomalyAlert(
        id = UUID.randomUUID(),
        userId = transaction.userId,
        transactionId = requireNotNull(transaction.id),
        anomalyScore = scoring.score,
        threshold = scoring.threshold,
        features = scoring.features,
        title = scoring.title,
        explanation = scoring.explanation,
        status = AnomalyStatus.pending,
        createdAt = Instant.parse("2026-07-09T20:00:00Z")
    )

    private fun transaction(
        amount: String,
        categoryId: UUID?,
        merchantId: UUID?,
        occurredAt: String
    ) = Transaction(
        id = UUID.randomUUID(),
        userId = UUID.randomUUID(),
        amount = amount.toBigDecimal(),
        currency = "MYR",
        amountMyr = amount.toBigDecimal(),
        fxRate = BigDecimal.ONE,
        merchantId = merchantId,
        categoryId = categoryId,
        description = null,
        occurredAt = Instant.parse(occurredAt)
    )
}

private object HstInspiredAnomalyScorerTestFixture {
    fun highRiskFeatures() = AnomalyFeatureVector(
        amount = "100.00",
        currency = "MYR",
        merchantId = "merchant",
        merchantName = "New Merchant",
        categoryId = "category",
        categoryName = "Food & Dining",
        hourOfDay = 3,
        dayOfWeek = 4,
        hourSin = BigDecimal.ZERO,
        hourCos = BigDecimal.ONE,
        daySin = BigDecimal.ZERO,
        dayCos = BigDecimal.ONE,
        amountDeviation = BigDecimal.ONE,
        merchantRarity = BigDecimal.ONE,
        categoryRarity = BigDecimal.ZERO,
        timeRarity = BigDecimal.ONE,
        spendingVelocity = BigDecimal.ONE,
        gradualDrift = BigDecimal.ZERO,
        recentSpendTotal = "100.00",
        reasonCodes = listOf(TransactionFeatureExtractor.AMOUNT_REASON),
        feedbackSignature = "merchant|category|UNUSUALLY_LARGE_AMOUNT"
    )
}
