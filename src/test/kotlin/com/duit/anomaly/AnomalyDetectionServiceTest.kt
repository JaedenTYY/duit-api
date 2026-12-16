package com.duit.anomaly

import com.duit.transaction.Transaction
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class AnomalyDetectionServiceTest {
    private val modelRepository = mockk<AnomalyModelRepository>()
    private val alertRepository = mockk<AnomalyAlertRepository>()
    private val processingResultRepository = mockk<AnomalyProcessingResultRepository>()
    private val historyRepository = mockk<AnomalyTransactionHistoryRepository>()
    private val properties = properties()
    private val extractor = TransactionFeatureExtractor("Asia/Kuala_Lumpur")
    private val projector = HstFeatureProjector(properties)
    private val scorer = HstAnomalyScorer(properties)
    private val updater = OnlineAnomalyModelUpdater("Asia/Kuala_Lumpur")
    private val service = service(properties)

    init {
        every {
            processingResultRepository.findByTransactionIdAndUserId(any(), any())
        } returns Mono.empty()
        every {
            processingResultRepository.save(any(), any(), any(), any(), any())
        } returns Mono.empty()
    }

    @Test
    fun `repeated contextual dismissals affect alert decision but retain financial and maximum-score alerts`() {
        val features = AnomalyFeatureVector(
            merchantId = "merchant",
            categoryId = "category",
            feedbackSignature = "known-context",
            reasonCodes = listOf(TransactionFeatureExtractor.TIME_REASON)
        )
        val score = AnomalyScoringResult(
            score = BigDecimal("0.96"),
            threshold = BigDecimal("0.95"),
            rawHstMassDepthScore = 8.0,
            title = "Unusual time",
            explanation = "Test source",
            features = features,
            isAnomaly = true,
            coldStart = false
        )
        val feedback = OnlineAnomalyModel(dismissedSignatures = mapOf("known-context" to 2))
        assertEquals(score.copy(isAnomaly = false), applyDismissalFeedback(score, feedback))
        assertEquals(score, applyDismissalFeedback(score, OnlineAnomalyModel()))
        assertTrue(applyDismissalFeedback(score.copy(score = BigDecimal.ONE), feedback).isAnomaly)
        val financial = features.copy(reasonCodes = features.reasonCodes + TransactionFeatureExtractor.AMOUNT_REASON)
        assertTrue(applyDismissalFeedback(score.copy(features = financial), feedback).isAnomaly)
        assertTrue(applyDismissalFeedback(score.copy(features = features.copy(merchantId = null)), feedback).isAnomaly)
    }

    @Test
    fun `new user remains cold start and model is saved without alert`() = runBlocking {
        val transaction = transaction("20.0000")
        val savedModel = slot<OnlineAnomalyModel>()
        every { modelRepository.initializeAndLock(transaction.userId) } returns Mono.just(OnlineAnomalyModel())
        every {
            historyRepository.findBootstrapHistory(
                transaction.userId,
                requireNotNull(transaction.id),
                properties.hst.bootstrapLimit
            )
        } returns Flux.empty()
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(transaction.userId, capture(savedModel)) } returns Mono.empty()

        val result = service.processTransaction(transaction)

        assertTrue(result.scoring.coldStart)
        assertFalse(result.scoring.isAnomaly)
        assertNull(result.alert)
        assertEquals(1, savedModel.captured.hst!!.referenceSamples)
        assertEquals(1, savedModel.captured.observationCount)
        verify(exactly = 0) { alertRepository.save(any(), any(), any(), any()) }
    }

    @Test
    fun `legacy state rebuilds history in stream order without bootstrap alerts`() = runBlocking {
        val userId = UUID.randomUUID()
        val normalCategoryId = UUID.randomUUID()
        val normalMerchantId = UUID.randomUUID()
        val transaction = transaction(
            "9999.0000",
            userId = userId,
            categoryId = UUID.randomUUID(),
            merchantId = UUID.randomUUID(),
            occurredAt = "2026-07-10T19:00:00Z"
        )
        val history = listOf(
            transaction("20.0000", userId, normalCategoryId, normalMerchantId, "2026-07-01T04:00:00Z"),
            transaction("20.0000", userId, normalCategoryId, normalMerchantId, "2026-07-02T04:00:00Z"),
            transaction("20.0000", userId, normalCategoryId, normalMerchantId, "2026-07-03T04:00:00Z"),
            transaction("20.0000", userId, normalCategoryId, normalMerchantId, "2026-07-04T04:00:00Z")
        )
        val legacy = OnlineAnomalyModel(
            observationCount = 99,
            dismissedSignatures = mapOf("preserved" to 2)
        )
        val savedModel = slot<OnlineAnomalyModel>()
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(legacy)
        every {
            historyRepository.findBootstrapHistory(
                userId,
                requireNotNull(transaction.id),
                properties.hst.bootstrapLimit
            )
        } returns Flux.fromIterable(history)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Food & Dining"))
        every { modelRepository.save(userId, capture(savedModel)) } returns Mono.empty()
        every { alertRepository.save(userId, requireNotNull(transaction.id), transaction.occurredAt, any()) } answers {
            Mono.just(alert(transaction, arg(3)))
        }

        val result = service.processTransaction(transaction)

        assertFalse(result.scoring.coldStart)
        assertNotNull(result.alert)
        assertEquals(HstAnomalyScorer.ALGORITHM, savedModel.captured.algorithm)
        assertEquals(HstAnomalyScorer.MODEL_VERSION, savedModel.captured.modelVersion)
        assertEquals(5, savedModel.captured.observationCount)
        assertEquals(Instant.parse("2026-07-01T04:00:00Z"), savedModel.captured.firstObservedAt)
        assertEquals(2, savedModel.captured.dismissedSignatures["preserved"])
        verify(exactly = 1) { alertRepository.save(userId, transaction.id!!, transaction.occurredAt, any()) }
    }

    @Test
    fun `partially bootstrapped user stays cold and continues learning with live transaction`() = runBlocking {
        val userId = UUID.randomUUID()
        val transaction = transaction("20.0000", userId = userId, occurredAt = "2026-07-04T04:00:00Z")
        val history = (1..2).map { day ->
            transaction(
                "20.0000",
                userId = userId,
                occurredAt = "2026-07-0${day}T04:00:00Z"
            )
        }
        val savedModel = slot<OnlineAnomalyModel>()
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(OnlineAnomalyModel())
        every {
            historyRepository.findBootstrapHistory(userId, transaction.id!!, properties.hst.bootstrapLimit)
        } returns Flux.fromIterable(history)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(userId, capture(savedModel)) } returns Mono.empty()

        val result = service.processTransaction(transaction)

        assertTrue(result.scoring.coldStart)
        assertEquals(3, savedModel.captured.hst!!.referenceSamples)
        assertEquals(3, savedModel.captured.observationCount)
        verify(exactly = 0) { alertRepository.save(any(), any(), any(), any()) }
    }

    @Test
    fun `corrupt current-version state is rebuilt from history instead of used`() = runBlocking {
        val userId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val current = transaction(
            "20.0000",
            userId,
            categoryId,
            merchantId,
            "2026-07-05T04:00:00Z"
        )
        val trained = trainedModel(userId, categoryId, merchantId)
        val state = requireNotNull(trained.hst)
        val corruptState = state.copy(
            trees = listOf(
                state.trees.first().copy(reference = mutableMapOf(1L to 0))
            ) + state.trees.drop(1)
        )
        val history = (1..4).map { day ->
            transaction(
                "20.0000",
                userId,
                categoryId,
                merchantId,
                "2026-07-0${day}T04:00:00Z"
            )
        }
        val savedModel = slot<OnlineAnomalyModel>()
        every { modelRepository.initializeAndLock(userId) } returns
            Mono.just(trained.copy(hst = corruptState))
        every {
            historyRepository.findBootstrapHistory(
                userId,
                current.id!!,
                properties.hst.bootstrapLimit
            )
        } returns Flux.fromIterable(history)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(userId, capture(savedModel)) } returns Mono.empty()

        service.processTransaction(current)

        assertEquals(5, savedModel.captured.observationCount)
        assertTrue(savedModel.captured.hst!!.hasValidInvariants())
        verify(exactly = 1) {
            historyRepository.findBootstrapHistory(userId, current.id!!, properties.hst.bootstrapLimit)
        }
    }

    @Test
    fun `established model creates alert and stores normalized HST score`() = runBlocking {
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val model = trainedModel(userId, categoryId, merchantId)
        val transaction = transaction(
            "9999.0000",
            userId = userId,
            categoryId = UUID.randomUUID(),
            merchantId = UUID.randomUUID(),
            occurredAt = "2026-07-09T19:00:00Z"
        )
        val persistedScore = slot<AnomalyScoringResult>()
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(model)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Other"))
        every { modelRepository.save(userId, any()) } returns Mono.empty()
        every {
            alertRepository.save(userId, transaction.id!!, transaction.occurredAt, capture(persistedScore))
        } answers { Mono.just(alert(transaction, persistedScore.captured)) }

        val result = service.processTransaction(transaction)

        assertTrue(result.scoring.isAnomaly)
        assertNotNull(result.scoring.rawHstMassDepthScore)
        assertEquals(result.scoring.score, result.alert!!.anomalyScore)
        assertEquals(result.scoring.score, persistedScore.captured.score)
        assertTrue(result.scoring.score in BigDecimal.ZERO..BigDecimal.ONE)
    }

    @Test
    fun `established normal transaction does not create alert`() = runBlocking {
        val strictProperties = properties(threshold = 1.0)
        val strictService = service(strictProperties)
        val userId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val model = trainedModel(userId, categoryId, merchantId, strictProperties)
        val transaction = transaction(
            "20.0000",
            userId = userId,
            categoryId = categoryId,
            merchantId = merchantId,
            occurredAt = "2026-07-05T04:00:00Z"
        )
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(model)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(userId, any()) } returns Mono.empty()

        val result = strictService.processTransaction(transaction)

        assertFalse(result.scoring.isAnomaly)
        assertNull(result.alert)
        verify(exactly = 0) { alertRepository.save(any(), any(), any(), any()) }
    }

    @Test
    fun `dismiss records feedback without rewriting original alert score`() = runBlocking {
        val userId = UUID.randomUUID()
        val transaction = transaction("500.0000", userId = userId)
        val scoring = scoringResult(BigDecimal("0.990000"))
        val existing = alert(transaction, scoring)
        val dismissed = existing.copy(status = AnomalyStatus.dismissed)
        val model = OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = scorer.initialState()
        )
        val savedModel = slot<OnlineAnomalyModel>()
        every { alertRepository.findByIdAndUserId(existing.id, userId) } returns Mono.just(existing)
        every {
            alertRepository.resolvePending(existing.id, userId, AnomalyStatus.dismissed)
        } returns Mono.just(dismissed)
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(model)
        every { modelRepository.save(userId, capture(savedModel)) } returns Mono.empty()

        val response = service.resolve(
            userId,
            existing.id,
            ResolveAnomalyRequest(AnomalyStatus.dismissed)
        )

        assertEquals(scoring.score, response.anomalyScore)
        assertEquals(1, savedModel.captured.dismissedSignatures[scoring.features.feedbackSignature])
        verify(exactly = 1) {
            alertRepository.resolvePending(existing.id, userId, AnomalyStatus.dismissed)
        }
    }

    @Test
    fun `sequential duplicate returns original alert without updating model twice`() = runBlocking {
        val userId = UUID.randomUUID()
        val transaction = transaction(
            "9999.0000",
            userId = userId,
            categoryId = UUID.randomUUID(),
            merchantId = UUID.randomUUID(),
            occurredAt = "2026-07-09T19:00:00Z"
        )
        var currentModel = trainedModel(userId, UUID.randomUUID(), UUID.randomUUID())
        var storedResult: StoredAnomalyProcessingResult? = null
        val uniqueAlertId = UUID.randomUUID()
        every { modelRepository.initializeAndLock(userId) } answers { Mono.just(currentModel) }
        every {
            processingResultRepository.findByTransactionIdAndUserId(transaction.id!!, userId)
        } answers {
            storedResult?.let { Mono.just(it) } ?: Mono.empty()
        }
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Other"))
        every { modelRepository.save(userId, any()) } answers {
            currentModel = secondArg()
            Mono.empty()
        }
        every { alertRepository.save(userId, transaction.id!!, transaction.occurredAt, any()) } answers {
            Mono.just(alert(transaction, arg(3)).copy(id = uniqueAlertId))
        }
        every {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                userId,
                any(),
                uniqueAlertId
            )
        } answers {
            storedResult = storedResult(transaction, arg(3), uniqueAlertId)
            Mono.empty()
        }
        every { alertRepository.findByIdAndUserId(uniqueAlertId, userId) } answers {
            Mono.just(alert(transaction, requireNotNull(storedResult).scoring).copy(id = uniqueAlertId))
        }

        val first = service.processTransaction(transaction)
        val modelAfterFirst = currentModel.deepCopyMasses()
        val duplicate = service.processTransaction(transaction)

        assertEquals(first.scoring, duplicate.scoring)
        assertEquals(uniqueAlertId, first.alert!!.id)
        assertEquals(uniqueAlertId, duplicate.alert!!.id)
        assertEquals(modelAfterFirst, currentModel)
        verify(exactly = 2) { modelRepository.initializeAndLock(userId) }
        verify(exactly = 1) { modelRepository.save(userId, any()) }
        verify(exactly = 1) {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                userId,
                any(),
                uniqueAlertId
            )
        }
        verify(exactly = 1) { alertRepository.save(userId, transaction.id!!, transaction.occurredAt, any()) }
    }

    @Test
    fun `normal duplicate returns persisted result without model or alert change`() = runBlocking {
        val strictProperties = properties(threshold = 1.0)
        val strictService = service(strictProperties)
        val userId = UUID.randomUUID()
        val categoryId = UUID.randomUUID()
        val merchantId = UUID.randomUUID()
        val transaction = transaction(
            "20.0000",
            userId,
            categoryId,
            merchantId,
            "2026-07-05T04:00:00Z"
        )
        var currentModel = trainedModel(userId, categoryId, merchantId, strictProperties)
        var storedResult: StoredAnomalyProcessingResult? = null
        every { modelRepository.initializeAndLock(userId) } answers { Mono.just(currentModel) }
        every {
            processingResultRepository.findByTransactionIdAndUserId(transaction.id!!, userId)
        } answers { storedResult?.let { Mono.just(it) } ?: Mono.empty() }
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(userId, any()) } answers {
            currentModel = secondArg()
            Mono.empty()
        }
        every {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                userId,
                any(),
                null
            )
        } answers {
            storedResult = storedResult(transaction, arg(3), null)
            Mono.empty()
        }

        val first = strictService.processTransaction(transaction)
        val modelAfterFirst = currentModel.deepCopyMasses()
        val duplicate = strictService.processTransaction(transaction)

        assertFalse(first.scoring.isAnomaly)
        assertNull(first.alert)
        assertEquals(first, duplicate)
        assertEquals(modelAfterFirst, currentModel)
        verify(exactly = 1) { modelRepository.save(userId, any()) }
        verify(exactly = 1) {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                userId,
                any(),
                null
            )
        }
        verify(exactly = 0) { alertRepository.save(any(), any(), any(), any()) }
    }

    @Test
    fun `cold start duplicate contributes exactly one reference observation`() = runBlocking {
        val transaction = transaction("20.0000")
        var currentModel = OnlineAnomalyModel()
        var storedResult: StoredAnomalyProcessingResult? = null
        every { modelRepository.initializeAndLock(transaction.userId) } answers {
            Mono.just(currentModel)
        }
        every {
            processingResultRepository.findByTransactionIdAndUserId(
                transaction.id!!,
                transaction.userId
            )
        } answers { storedResult?.let { Mono.just(it) } ?: Mono.empty() }
        every {
            historyRepository.findBootstrapHistory(
                transaction.userId,
                transaction.id!!,
                properties.hst.bootstrapLimit
            )
        } returns Flux.empty()
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("Usual Merchant", "Food & Dining"))
        every { modelRepository.save(transaction.userId, any()) } answers {
            currentModel = secondArg()
            Mono.empty()
        }
        every {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                transaction.userId,
                any(),
                null
            )
        } answers {
            storedResult = storedResult(transaction, arg(3), null)
            Mono.empty()
        }

        val first = service.processTransaction(transaction)
        val duplicate = service.processTransaction(transaction)

        assertTrue(first.scoring.coldStart)
        assertEquals(first, duplicate)
        assertEquals(1, currentModel.observationCount)
        assertEquals(1, currentModel.hst!!.referenceSamples)
        verify(exactly = 1) { modelRepository.save(transaction.userId, any()) }
        verify(exactly = 1) {
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                transaction.userId,
                any(),
                null
            )
        }
    }

    @Test
    fun `alert listing remains owner scoped through repository contract`() = runBlocking {
        val userId = UUID.randomUUID()
        val ownedTransaction = transaction("500.0000", userId = userId)
        val ownedAlert = alert(ownedTransaction, scoringResult(BigDecimal("0.990000")))
        every { alertRepository.findByUserId(userId) } returns Flux.just(ownedAlert)

        val result = service.list(userId)

        assertEquals(listOf(ownedAlert.id), result.map { it.id })
        verify(exactly = 1) { alertRepository.findByUserId(userId) }
    }

    @Test
    fun `model lock score update save and alert are in transactional method order`() = runBlocking {
        val userId = UUID.randomUUID()
        val transaction = transaction("9999.0000", userId = userId)
        val model = trainedModel(userId, transaction.categoryId, transaction.merchantId)
        every { modelRepository.initializeAndLock(userId) } returns Mono.just(model)
        every { alertRepository.transactionContext(any(), any()) } returns
            Mono.just(TransactionContext("New Merchant", "Other"))
        every { modelRepository.save(userId, any()) } returns Mono.empty()
        every { alertRepository.save(userId, transaction.id!!, transaction.occurredAt, any()) } answers {
            Mono.just(alert(transaction, arg(3)))
        }

        service.processTransaction(transaction)

        val processMethod = AnomalyDetectionService::class.java.declaredMethods
            .first { it.name == "processTransaction" }
        assertNotNull(processMethod.getAnnotation(Transactional::class.java))
        verifyOrder {
            modelRepository.initializeAndLock(userId)
            processingResultRepository.findByTransactionIdAndUserId(transaction.id!!, userId)
            alertRepository.transactionContext(any(), any())
            modelRepository.save(userId, any())
            alertRepository.save(userId, transaction.id!!, transaction.occurredAt, any())
            processingResultRepository.save(
                transaction.id!!,
                transaction.occurredAt,
                userId,
                any(),
                any()
            )
        }
    }

    private fun service(config: AnomalyProperties) = AnomalyDetectionService(
        modelRepository,
        alertRepository,
        processingResultRepository,
        historyRepository,
        extractor,
        HstFeatureProjector(config),
        HstAnomalyScorer(config),
        updater,
        config
    )

    private fun trainedModel(
        userId: UUID,
        categoryId: UUID?,
        merchantId: UUID?,
        config: AnomalyProperties = properties
    ): OnlineAnomalyModel {
        val localProjector = HstFeatureProjector(config)
        val localScorer = HstAnomalyScorer(config)
        var model = OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = localScorer.initialState()
        )
        repeat(config.hst.windowSize) { index ->
            val historical = transaction(
                "20.0000",
                userId = userId,
                categoryId = categoryId,
                merchantId = merchantId,
                occurredAt = "2026-07-${(index + 1).toString().padStart(2, '0')}T04:00:00Z"
            )
            val features = extractor.extract(
                historical,
                TransactionContext("Usual Merchant", "Food & Dining"),
                model
            )
            val outcome = localScorer.observe(
                localProjector.project(historical, features),
                features,
                model.hst!!
            )
            model = updater.update(model.copy(hst = outcome.state), historical)
        }
        return model
    }

    private fun properties(threshold: Double = 0.8) = AnomalyProperties(
        hst = HstProperties(
            treeCount = 5,
            maxDepth = 5,
            windowSize = 4,
            sizeLimit = 1,
            threshold = threshold,
            randomSeed = 42,
            amountReferenceMyr = 10_000.0,
            bootstrapLimit = 8
        )
    )

    private fun scoringResult(score: BigDecimal) = AnomalyScoringResult(
        score = score,
        threshold = BigDecimal("0.800000"),
        rawHstMassDepthScore = 1.0,
        title = "Unusual transaction",
        explanation = "Explanation",
        features = AnomalyFeatureVector(feedbackSignature = "feedback"),
        isAnomaly = true,
        coldStart = false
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

    private fun storedResult(
        transaction: Transaction,
        scoring: AnomalyScoringResult,
        alertId: UUID?
    ) = StoredAnomalyProcessingResult(
        transactionId = requireNotNull(transaction.id),
        transactionOccurredAt = transaction.occurredAt,
        userId = transaction.userId,
        scoring = scoring,
        alertId = alertId,
        processedAt = Instant.parse("2026-07-09T20:00:01Z")
    )

    private fun OnlineAnomalyModel.deepCopyMasses(): OnlineAnomalyModel {
        val state = hst
        return copy(
            hst = state?.copy(
                trees = state.trees.map { tree ->
                    HalfSpaceTreeMassState(
                        reference = tree.reference.toMutableMap(),
                        latest = tree.latest.toMutableMap()
                    )
                }
            )
        )
    }

    private fun transaction(
        amount: String,
        userId: UUID = UUID.randomUUID(),
        categoryId: UUID? = UUID.randomUUID(),
        merchantId: UUID? = UUID.randomUUID(),
        occurredAt: String = "2026-07-09T04:00:00Z"
    ) = Transaction(
        id = UUID.randomUUID(),
        userId = userId,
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
