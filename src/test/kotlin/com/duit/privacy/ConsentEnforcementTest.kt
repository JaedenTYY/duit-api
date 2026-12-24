package com.duit.privacy

import com.duit.financial.ReportingPeriodPolicy
import com.duit.financial.WeeklyReportingPeriod
import com.duit.gmail.EmailReceiptParsingService
import com.duit.gmail.GmailConnection
import com.duit.gmail.GmailConnectionService
import com.duit.gmail.GmailConnectionStatus
import com.duit.gmail.GmailMessage
import com.duit.gmail.GmailMessageProviderService
import com.duit.gmail.GmailRepository
import com.duit.gmail.GmailSyncService
import com.duit.gmail.GoogleGmailOAuthClient
import com.duit.gmail.GmailOAuthStateService
import com.duit.insight.EnabledInsightSchedule
import com.duit.insight.Insight
import com.duit.insight.InsightNarrativeService
import com.duit.insight.InsightSchedulePreference
import com.duit.insight.PeriodTotal
import com.duit.insight.TransactionInsightAggregationRepository
import com.duit.insight.WeeklyInsightGeneratorService
import com.duit.insight.WeeklyInsightScheduleRepository
import com.duit.insight.WeeklyInsightScheduler
import com.duit.ratelimit.ConsumedRateLimitPermit
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import com.duit.receipt.AiExtractionService
import com.duit.receipt.OcrResult
import com.duit.receipt.OcrService
import com.duit.receipt.ReceiptPersistenceService
import com.duit.receipt.ReceiptService
import com.duit.statement.StatementParsingService
import com.duit.statement.StatementRepository
import com.duit.statement.StatementService
import com.duit.statement.StatementUploadResponse
import com.duit.statement.PdfStatementTextExtractor
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import reactor.test.publisher.PublisherProbe
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Every path that sends something out of Duit, called as the API would call it, by a user who has not allowed it. */
class ConsentEnforcementTest {
    private val user = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val guard = mockk<DeletionGuard> {
        every { ensureActive(any()) } returns Mono.empty()
        coEvery { ensureActiveSuspend(any()) } returns Unit
    }
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())

    private fun refused(result: Mono<*>) {
        StepVerifier.create(result).expectError(ConsentRequiredException::class.java).verify(Duration.ofSeconds(5))
    }

    /** Allowed at the first check, withdrawn by the next one. */
    private fun withdrawnMidway(): ConsentService = mockk {
        every { require(any(), any()) } returnsMany
            listOf(Mono.empty(), Mono.error(ConsentRequiredException(ConsentPurpose.receipt_scan)))
    }

    private fun receipts(ocr: OcrService, ai: AiExtractionService, saved: ReceiptPersistenceService, consents: ConsentService) =
        ReceiptService(ocr, ai, mockk(), saved, mockk(), mockk(), mockk(), mockk(), guard, consents)

    @Test
    fun `a receipt photo is not sent to OCR`() {
        val ocr = mockk<OcrService>()
        val ai = mockk<AiExtractionService>()
        val saved = mockk<ReceiptPersistenceService>()
        assertThrows<ConsentRequiredException> {
            runBlocking { receipts(ocr, ai, saved, refusedConsents()).processReceipt(user, jpeg, "image/jpeg") }
        }
        verify { listOf(ocr, ai, saved) wasNot Called }
    }

    @Test
    fun `withdrawing while OCR runs keeps its text from the AI and saves nothing`() {
        val ocr = mockk<OcrService> { coEvery { performOcr(any(), any()) } returns OcrResult("Cafe Total 5", 0.9, "fake") }
        val ai = mockk<AiExtractionService>()
        val saved = mockk<ReceiptPersistenceService>()
        assertThrows<ConsentRequiredException> {
            runBlocking { receipts(ocr, ai, saved, withdrawnMidway()).processReceipt(user, jpeg, "image/jpeg") }
        }
        coVerify(exactly = 1) { ocr.performOcr(any(), any()) }
        verify { listOf(ai, saved) wasNot Called }
    }

    @Test
    fun `statement text is not sent to the AI`() {
        val ai = PublisherProbe.empty<List<com.duit.statement.StatementDraftRow>>()
        val permit = ConsumedRateLimitPermit(
            RateLimitPolicyNames.STATEMENT_PROCESSING, RateLimitSubject(RateLimitSubjectTypes.USER, user.toString())
        )
        val service = StatementService(
            mockk<StatementRepository> { every { findUploadByHash(user, any()) } returns Mono.empty() },
            mockk(),
            mockk(relaxed = true),
            mockk<PdfStatementTextExtractor> { every { extract(any()) } returns Mono.just("18/12 GRAB 18.50") },
            mockk<StatementParsingService> { every { parse(any()) } returns ai.mono() },
            mockk { every { fileHash(any()) } returns "hash" },
            mockk(),
            mockk<RateLimitCoordinator> {
                every { protectAfterRateCheck<StatementUploadResponse>(permit, any()) } answers
                    { secondArg<() -> Mono<StatementUploadResponse>>()() }
            },
            guard,
            refusedConsents()
        )
        refused(service.upload(user, "statement.pdf", "application/pdf", "%PDF".toByteArray(), permit))
        ai.assertWasNotSubscribed()
    }

    private fun connection(oauth: GoogleGmailOAuthClient, state: GmailOAuthStateService) = GmailConnectionService(
        mockk(), mockk { every { providerName } returns "google" }, state, oauth, mockk(), mockk(), mockk(), mockk(), guard, refusedConsents()
    )

    @Test
    fun `Gmail cannot be connected, not even by finishing a sign-in that was already open`() {
        val exchange = PublisherProbe.empty<com.duit.gmail.GoogleTokenResponse>()
        val oauth = mockk<GoogleGmailOAuthClient> { every { exchangeCode(any()) } returns exchange.mono() }
        val state = mockk<GmailOAuthStateService> { every { consume("state") } returns Mono.just(user) }
        refused(connection(oauth, state).connect(user))
        refused(connection(oauth, state).completeGoogleConnection("code", "state"))
        verify(exactly = 0) { state.create(any()) }
        exchange.assertWasNotSubscribed()
    }

    private fun gmailSync(consents: ConsentService, messages: GmailMessageProviderService, parsing: EmailReceiptParsingService) =
        GmailSyncService(
            mockk<GmailRepository> {
                every { findConnection(user) } returns Mono.just(mockk<GmailConnection> {
                    every { status } returns GmailConnectionStatus.connected
                    every { encryptedRefreshToken } returns "encrypted-test-value"
                })
                every { messageExists(any(), any()) } returns Mono.just(false)
            },
            messages, parsing, mockk(), mockk(), guard, consents
        )

    @Test
    fun `Gmail is not read, and withdrawing during a sync keeps the remaining emails from the AI`() {
        val email = GmailMessage("id-1", "shop@example.test", "Receipt", Instant.EPOCH, "Total RM 5.00")
        val messages = mockk<GmailMessageProviderService> {
            every { providerName } returns "google"
            every { messages(any()) } returns Flux.just(email)
        }
        val ai = PublisherProbe.empty<com.duit.gmail.ParsedEmailReceipt>()
        val parsing = mockk<EmailReceiptParsingService> { every { parse(any()) } returns ai.mono() }

        refused(gmailSync(refusedConsents(), messages, parsing).sync(user))
        verify(exactly = 0) { messages.messages(any()) }

        refused(gmailSync(withdrawnMidway(), messages, parsing).sync(user))
        verify(exactly = 1) { messages.messages(any()) }
        ai.assertWasNotSubscribed()
    }

    @Test
    fun `spending totals are not sent for a weekly review`() {
        val ai = PublisherProbe.empty<com.duit.insight.InsightNarrative>()
        val spending = mockk<TransactionInsightAggregationRepository> {
            every { total(any(), any(), any()) } returns Mono.just(PeriodTotal(BigDecimal("150.0000"), 5))
            every { categoryTotals(any(), any(), any()) } returns Flux.empty()
            every { merchantTotals(any(), any(), any()) } returns Flux.empty()
            every { largestTransactions(any(), any(), any()) } returns Flux.empty()
            every { billSettlementAggregate(any(), any(), any()) } returns Mono.empty()
        }
        val service = WeeklyInsightGeneratorService(
            spending, mockk(), mockk<InsightNarrativeService> { every { generate(any()) } returns ai.mono() },
            mockk(), Clock.systemUTC(), ReportingPeriodPolicy(), guard, refusedConsents()
        )
        refused(service.generate(user))
        ai.assertWasNotSubscribed()
    }

    @Test
    fun `the weekly schedule skips only the user who withdrew`() {
        val withdrawn = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val preference = InsightSchedulePreference(true, "Asia/Kuala_Lumpur")
        val schedules = mockk<WeeklyInsightScheduleRepository> {
            every { enabled() } returns Flux.just(user, withdrawn).map { EnabledInsightSchedule(it, preference, null) }
            every { get(any<UUID>()) } returns Mono.just(preference)
            every { markComplete(any(), any(), any()) } returns Mono.empty()
        }
        val generator = mockk<WeeklyInsightGeneratorService> {
            every { generateCompletedWeek(any(), any<WeeklyReportingPeriod>()) } returns Mono.empty()
        }
        val limits = mockk<RateLimitCoordinator> {
            every { protect<Insight>(any(), any<RateLimitSubject>(), any(), any()) } answers { arg<() -> Mono<Insight>>(3)() }
        }
        val values = mockk<ReactiveValueOperations<String, String>> {
            every { setIfAbsent(any(), any(), any<Duration>()) } returns Mono.just(true)
        }
        val redis = mockk<ReactiveStringRedisTemplate> { every { opsForValue() } returns values }
        val consents = mockk<ConsentService> {
            every { isGranted(any(), ConsentPurpose.weekly_insight) } answers { Mono.just(firstArg<UUID>() == user) }
        }
        val scheduler = WeeklyInsightScheduler(
            schedules, generator, ReportingPeriodPolicy(), guard, limits, redis, consents, Clock.systemUTC()
        )

        StepVerifier.create(scheduler.generateDue()).verifyComplete()

        verify(exactly = 1) { generator.generateCompletedWeek(user, any()) }
        verify(exactly = 0) { generator.generateCompletedWeek(withdrawn, any()) }
    }

    @Test
    fun `Google Drive cannot be connected or exported to`() {
        val stored = PublisherProbe.of(Mono.just(true))
        val values = mockk<ReactiveValueOperations<String, String>> {
            every { set(any(), any(), any<Duration>()) } returns stored.mono()
            every { getAndDelete(any()) } returns Mono.just("export:$user")
        }
        val drive = mockk<GoogleDriveClient>()
        val service = DriveExportService(
            mockk { every { opsForValue() } returns values }, mockk(), drive, mockk(), mockk(), refusedConsents(), Clock.systemUTC()
        )
        refused(service.start(user))
        refused(service.connect(user))
        stored.assertWasNotSubscribed()
        verify(exactly = 0) { drive.authorizationUrl(any(), any()) }
        refused(service.complete("code", "a".repeat(64)))
        verify(exactly = 0) { drive.exchangeCode(any()) }
    }
}
