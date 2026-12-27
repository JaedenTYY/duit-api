package com.duit.privacy

import com.duit.profile.FinancialGoal
import com.duit.profile.FinancialHabitsResponse
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DataBufferFactory
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipFile

class PrivacyExportServiceTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `real ZIP has deterministic allowlisted entries manifest counts and protected CSV`() {
        val userId = UUID.randomUUID()
        val repository = mockk<PrivacyExportRepository>()
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val guard = mockk<DeletionGuard>()
        every { guard.ensureActive(userId) } returns Mono.empty()
        val now = Instant.parse("2026-08-02T00:00:00Z")
        every { repository.profile(userId) } returns Mono.just(
            ExportProfile(userId, "person@example.test", "Person", "MYR", true, now, now,
                    FinancialHabitsResponse(null, null, null, null, FinancialGoal.SAVE, now, now))
        )
        every { repository.transactions(userId) } returns Flux.just(
            transaction("=Formula Merchant", now),
            transaction("Second Merchant", now.plusSeconds(1))
        )
        val receiptId = UUID.randomUUID()
        every { repository.receipts(userId) } returns Flux.just(
            ExportReceipt(receiptId, "pending", "high", mapper.createObjectNode(), "sensitive OCR", now)
        )
        every { repository.receiptItems(userId) } returns Flux.just(
            ExportReceiptItem(
                UUID.randomUUID(), receiptId, "Receipt item", BigDecimal.ONE,
                BigDecimal("10.0000"), BigDecimal("10.0000"), now
            )
        )
        val uploadId = UUID.randomUUID()
        every { repository.statements(userId) } returns Flux.just(
            ExportStatement(uploadId, "statement.pdf", "pending", now, null)
        )
        every { repository.statementRows(userId) } returns Flux.just(
            statementRow(uploadId, 0, now)
        )
        every { repository.gmailConnections(userId) } returns Flux.just(
            ExportGmailConnection("provider@example.test", "gmail.readonly", "connected", now, null, now)
        )
        every { repository.emailExtractions(userId) } returns Flux.empty()
        val billId = UUID.randomUUID()
        val billItemId = UUID.randomUUID()
        val participantId = UUID.randomUUID()
        every { repository.bills(userId) } returns Flux.just(
            ExportBill(
                billId, "Bill", "active", "MYR", BigDecimal("10.0000"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("10.0000"), null, now.plusSeconds(3600),
                now, now
            )
        )
        every { repository.billItems(userId) } returns Flux.just(
            billItem(billId, billItemId, 0, now)
        )
        every { repository.billParticipants(userId) } returns Flux.just(
            billParticipant(billId, participantId, 0, now)
        )
        every { repository.billItemClaims(userId) } returns Flux.just(
            ExportBillItemClaim(UUID.randomUUID(), billId, participantId, billItemId, null, BigDecimal("10.0000"), now)
        )
        every { repository.insights(userId) } returns Flux.empty()
        every { repository.anomalies(userId) } returns Flux.empty()
        every { repository.anomalyAlerts(userId) } returns Flux.empty()
        every { repository.merchantPreferences(userId) } returns Flux.empty()
        every { repository.splitGroups(userId) } returns Flux.empty()
        every { repository.splitGroupMembers(userId) } returns Flux.empty()
        every { repository.splitGroupPayments(userId) } returns Flux.empty()
        every { repository.paymentQrProfiles(userId) } returns Flux.just(
            ExportPaymentQrProfile(UUID.randomUUID(), "bank", "Primary", null, "sensitive-qr-payload", true, now)
        )
        val service = PrivacyExportService(
            repository,
            mapper,
            PrivacyProperties(exportRoot = directory.toString()),
            guard,
            grantedConsents(),
            Clock.fixed(now, ZoneOffset.UTC),
            PrivacyExportFileOperations(),
            PrivacyExportMetrics(SimpleMeterRegistry())
        )

        val archive = requireNotNull(service.create(userId).block())
        assertThat(archive.path.fileName.toString()).startsWith("duit-privacy-").endsWith(".zip")
        assertThat(archive.path.fileName.toString()).doesNotContain(userId.toString())

        ZipFile(archive.path.toFile()).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertThat(names).containsExactly(
                "profile.json",
                "transactions.csv",
                "receipts.json",
                "receipt-items.json",
                "statement-imports.json",
                "statement-rows.json",
                "gmail.json",
                "bills.json",
                "bill-items.json",
                "bill-participants.json",
                "bill-item-claims.json",
                "split-groups.json",
                "split-group-members.json",
                "split-group-payments.json",
                "insights.json",
                "anomaly-data.json",
                "merchant-preferences.json",
                "payment-qr-profiles.json",
                "privacy-activity.json",
                "manifest.json"
            )
            names.filter { it.endsWith(".json") }.forEach { name ->
                mapper.readTree(zip.getInputStream(zip.getEntry(name)))
            }
            val profile = mapper.readTree(zip.getInputStream(zip.getEntry("profile.json")))
            assertThat(profile.at("/financialHabits/primaryGoal").asText()).isEqualTo("SAVE")
            val csv = zip.getInputStream(zip.getEntry("transactions.csv")).bufferedReader().readText()
            assertThat(csv.lines()[1]).contains("'=Formula Merchant")
            assertThat(csv.lines()[1]).contains("10.0000", "1.000000")
            assertThat(csv.indexOf("=Formula Merchant")).isLessThan(csv.indexOf("Second Merchant"))
            val manifest = mapper.readTree(zip.getInputStream(zip.getEntry("manifest.json")))
            assertThat(manifest.at("/schemaVersion").asInt()).isEqualTo(3)
            assertThat(manifest.at("/recordCounts/transactions").asLong()).isEqualTo(2)
            assertThat(manifest.at("/recordCounts/profile").asLong()).isEqualTo(1)
            assertThat(manifest.at("/recordCounts/statement-rows").asLong()).isEqualTo(1)
            assertThat(manifest.at("/recordCounts/bill-item-claims").asLong()).isEqualTo(1)

            val complete = names.joinToString("\n") { name ->
                zip.getInputStream(zip.getEntry(name)).bufferedReader().readText()
            }
            assertThat(complete).doesNotContain(
                "password_hash",
                "passwordHash",
                "encrypted_refresh_token",
                "refresh_token",
                "access_token",
                "share_token",
                "participant_token",
                "raw_hst_mass_depth_score"
            )
        }

        service.streamAndDelete(archive, DefaultDataBufferFactory.sharedInstance)
            .doOnNext(DataBufferUtils::release)
            .then()
            .block()
        assertThat(Files.exists(archive.path)).isFalse()
    }

    @Test
    fun `client cancellation removes the owned partial export file`() {
        val userId = UUID.randomUUID()
        val repository = mockk<PrivacyExportRepository>()
        val guard = mockk<DeletionGuard>()
        every { guard.ensureActive(userId) } returns Mono.empty()
        every { repository.profile(userId) } returns Mono.never()
        val service = PrivacyExportService(
            repository,
            jacksonObjectMapper().findAndRegisterModules(),
            PrivacyProperties(exportRoot = directory.toString()),
            guard,
            grantedConsents(),
            Clock.systemUTC(),
            PrivacyExportFileOperations(),
            PrivacyExportMetrics(SimpleMeterRegistry())
        )

        StepVerifier.create(service.create(userId))
            .thenAwait(Duration.ofMillis(100))
            .thenCancel()
            .verify()
        awaitDirectoryEmpty()
    }

    @Test
    fun `configured ZIP bound aborts a large export and removes the partial file`() {
        val userId = UUID.randomUUID()
        val now = Instant.parse("2026-08-02T00:00:00Z")
        val repository = mockk<PrivacyExportRepository>()
        val guard = mockk<DeletionGuard>()
        every { guard.ensureActive(userId) } returns Mono.empty()
        every { repository.profile(userId) } returns Mono.just(
            ExportProfile(userId, "person@example.test", "Person", "MYR", true, now, now)
        )
        every { repository.transactions(userId) } returns Flux.range(0, 500).map { index ->
            transaction(UUID.randomUUID().toString(), now.plusSeconds(index.toLong()))
        }
        every { repository.receipts(userId) } returns Flux.empty()
        every { repository.receiptItems(userId) } returns Flux.empty()
        every { repository.statements(userId) } returns Flux.empty()
        every { repository.statementRows(userId) } returns Flux.empty()
        every { repository.gmailConnections(userId) } returns Flux.empty()
        every { repository.emailExtractions(userId) } returns Flux.empty()
        every { repository.bills(userId) } returns Flux.empty()
        every { repository.billItems(userId) } returns Flux.empty()
        every { repository.billParticipants(userId) } returns Flux.empty()
        every { repository.billItemClaims(userId) } returns Flux.empty()
        every { repository.insights(userId) } returns Flux.empty()
        every { repository.anomalies(userId) } returns Flux.empty()
        every { repository.anomalyAlerts(userId) } returns Flux.empty()
        every { repository.merchantPreferences(userId) } returns Flux.empty()
        every { repository.splitGroups(userId) } returns Flux.empty()
        every { repository.splitGroupMembers(userId) } returns Flux.empty()
        every { repository.splitGroupPayments(userId) } returns Flux.empty()
        every { repository.paymentQrProfiles(userId) } returns Flux.empty()
        val service = PrivacyExportService(
            repository,
            jacksonObjectMapper().findAndRegisterModules(),
            PrivacyProperties(exportRoot = directory.toString(), maximumZipBytes = 1024),
            guard,
            grantedConsents(),
            Clock.fixed(now, ZoneOffset.UTC),
            PrivacyExportFileOperations(),
            PrivacyExportMetrics(SimpleMeterRegistry())
        )

        StepVerifier.create(service.create(userId))
            .expectError(PrivacyExportTooLargeException::class.java)
            .verify()

        Files.list(directory).use { files ->
            assertThat(files.toList()).isEmpty()
        }
    }

    @Test
    fun `response cancellation and stream-open failure both remove active export ownership`() {
        val now = Instant.parse("2026-08-04T00:00:00Z")
        val userId = UUID.randomUUID()
        val service = serviceWithEmptyRelationships(userId, now)
        val cancelledArchive = service.create(userId).block()!!

        StepVerifier.create(
            service.streamAndDelete(cancelledArchive, DefaultDataBufferFactory.sharedInstance)
                .doOnNext(DataBufferUtils::release)
        )
            .expectNextCount(1)
            .thenCancel()
            .verify()
        awaitFileMissing(cancelledArchive.path)

        val missingArchive = service.create(userId).block()!!
        Files.delete(missingArchive.path)
        StepVerifier.create(service.streamAndDelete(missingArchive, DefaultDataBufferFactory.sharedInstance))
            .expectError()
            .verify()
        assertThat(Files.exists(missingArchive.path)).isFalse()
    }

    @Test
    fun `response streaming failure removes the owned archive`() {
        val now = Instant.parse("2026-08-04T00:00:00Z")
        val userId = UUID.randomUUID()
        val service = serviceWithEmptyRelationships(userId, now)
        val archive = service.create(userId).block()!!
        val failingFactory = mockk<DataBufferFactory>()
        every { failingFactory.allocateBuffer(any()) } throws IllegalStateException("injected stream failure")

        StepVerifier.create(service.streamAndDelete(archive, failingFactory))
            .expectError(IllegalStateException::class.java)
            .verify()

        awaitFileMissing(archive.path)
    }

    @Test
    fun `failed response cleanup leaves file inactive and scheduled cleanup retries it`() {
        val now = Instant.parse("2026-08-04T00:00:00Z")
        val userId = UUID.randomUUID()
        val fileOperations = mockk<PrivacyExportFileOperations>()
        val meterRegistry = SimpleMeterRegistry()
        every { fileOperations.deleteIfExists(any()) } throws IOException("injected")
        val service = serviceWithEmptyRelationships(userId, now, fileOperations, meterRegistry)
        val archive = service.create(userId).block()!!

        service.streamAndDelete(archive, DefaultDataBufferFactory.sharedInstance)
            .doOnNext(DataBufferUtils::release)
            .then()
            .block()

        assertThat(Files.exists(archive.path)).isTrue()
        assertThat(
            meterRegistry.get("duit_privacy_export_cleanup_failures_total").counter().count()
        ).isEqualTo(1.0)
        Files.setLastModifiedTime(archive.path, FileTime.from(now.minus(Duration.ofHours(25))))
        every { fileOperations.deleteIfExists(any()) } answers {
            Files.deleteIfExists(firstArg())
        }

        assertThat(service.cleanupStaleFiles().block()).isEqualTo(1L)
        assertThat(Files.exists(archive.path)).isFalse()
    }

    @Test
    fun `statement and bill child entries stream beyond configured page size`() {
        val now = Instant.parse("2026-08-04T00:00:00Z")
        val userId = UUID.randomUUID()
        val uploadId = UUID.randomUUID()
        val billId = UUID.randomUUID()
        val repository = emptyRepository(userId, now)
        val guard = activeGuard(userId)
        every { repository.statements(userId) } returns Flux.just(
            ExportStatement(uploadId, "large.pdf", "pending", now, null)
        )
        every { repository.statementRows(userId) } returns Flux.range(0, STRESS_RECORDS)
            .map { statementRow(uploadId, it, now.plusSeconds(it.toLong())) }
        every { repository.bills(userId) } returns Flux.just(
            ExportBill(
                billId, "Large bill", "active", "MYR", BigDecimal("1.0000"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("1.0000"), null, now.plusSeconds(3600), now, now
            )
        )
        val itemIds = (0 until STRESS_RECORDS).map { UUID.randomUUID() }
        val participantIds = (0 until STRESS_RECORDS).map { UUID.randomUUID() }
        every { repository.billItems(userId) } returns Flux.range(0, STRESS_RECORDS)
            .map { billItem(billId, itemIds[it], it, now.plusSeconds(it.toLong())) }
        every { repository.billParticipants(userId) } returns Flux.range(0, STRESS_RECORDS)
            .map { billParticipant(billId, participantIds[it], it, now.plusSeconds(it.toLong())) }
        every { repository.billItemClaims(userId) } returns Flux.range(0, STRESS_RECORDS)
            .map {
                ExportBillItemClaim(
                    UUID.randomUUID(), billId, participantIds[it], itemIds[it], null, BigDecimal.ONE,
                    now.plusSeconds(it.toLong())
                )
            }
        val service = PrivacyExportService(
            repository,
            jacksonObjectMapper().findAndRegisterModules(),
            PrivacyProperties(exportRoot = directory.toString(), exportPageSize = STRESS_PAGE_SIZE),
            guard,
            grantedConsents(),
            Clock.fixed(now, ZoneOffset.UTC),
            PrivacyExportFileOperations(),
            PrivacyExportMetrics(SimpleMeterRegistry())
        )

        val archive = service.create(userId).block()!!
        ZipFile(archive.path.toFile()).use { zip ->
            listOf("statement-rows.json", "bill-items.json", "bill-participants.json", "bill-item-claims.json")
                .forEach { name ->
                    val records = jacksonObjectMapper().findAndRegisterModules()
                        .readTree(zip.getInputStream(zip.getEntry(name)))
                    assertThat(records.size()).isEqualTo(STRESS_RECORDS)
                }
        }
        service.delete(archive.path).block()
    }

    private fun transaction(merchant: String, occurredAt: Instant) = ExportTransaction(
        amount = BigDecimal("10.0000"),
        currency = "MYR",
        amountMyr = BigDecimal("10.0000"),
        fxRate = BigDecimal("1.000000"),
        merchant = merchant,
        category = "Food & Dining",
        description = "Description",
        source = "manual",
        occurredAt = occurredAt,
        createdAt = occurredAt
    )

    private fun statementRow(uploadId: UUID, index: Int, occurredAt: Instant) = ExportStatementRow(
        UUID.randomUUID(), uploadId, occurredAt, "Row $index", "Merchant $index",
        BigDecimal("1.0000"), "MYR", "debit", "Food & Dining", "HIGH", "pending", occurredAt
    )

    private fun billItem(billId: UUID, id: UUID, index: Int, createdAt: Instant) = ExportBillItem(
        id, billId, "Item $index", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, null, createdAt
    )

    private fun billParticipant(
        billId: UUID,
        id: UUID,
        index: Int,
        createdAt: Instant
    ) = ExportBillParticipant(
        id, billId, "Participant $index", BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO,
        BigDecimal.ONE, false, createdAt, createdAt
    )

    private fun serviceWithEmptyRelationships(
        userId: UUID,
        now: Instant,
        fileOperations: PrivacyExportFileOperations = PrivacyExportFileOperations(),
        meterRegistry: SimpleMeterRegistry = SimpleMeterRegistry()
    ): PrivacyExportService = PrivacyExportService(
        emptyRepository(userId, now),
        jacksonObjectMapper().findAndRegisterModules(),
        PrivacyProperties(exportRoot = directory.toString()),
        activeGuard(userId),
        grantedConsents(),
        Clock.fixed(now, ZoneOffset.UTC),
        fileOperations,
        PrivacyExportMetrics(meterRegistry)
    )

    private fun emptyRepository(userId: UUID, now: Instant): PrivacyExportRepository =
        mockk<PrivacyExportRepository>().also { repository ->
            every { repository.profile(userId) } returns Mono.just(
                ExportProfile(userId, "person@example.test", "Person", "MYR", true, now, now)
            )
            every { repository.transactions(userId) } returns Flux.empty()
            every { repository.receipts(userId) } returns Flux.empty()
            every { repository.receiptItems(userId) } returns Flux.empty()
            every { repository.statements(userId) } returns Flux.empty()
            every { repository.statementRows(userId) } returns Flux.empty()
            every { repository.gmailConnections(userId) } returns Flux.empty()
            every { repository.emailExtractions(userId) } returns Flux.empty()
            every { repository.bills(userId) } returns Flux.empty()
            every { repository.billItems(userId) } returns Flux.empty()
            every { repository.billParticipants(userId) } returns Flux.empty()
            every { repository.billItemClaims(userId) } returns Flux.empty()
            every { repository.insights(userId) } returns Flux.empty()
            every { repository.anomalies(userId) } returns Flux.empty()
            every { repository.anomalyAlerts(userId) } returns Flux.empty()
            every { repository.merchantPreferences(userId) } returns Flux.empty()
            every { repository.splitGroups(userId) } returns Flux.empty()
            every { repository.splitGroupMembers(userId) } returns Flux.empty()
        every { repository.splitGroupPayments(userId) } returns Flux.empty()
            every { repository.paymentQrProfiles(userId) } returns Flux.empty()
        }

    private fun activeGuard(userId: UUID): DeletionGuard = mockk<DeletionGuard>().also {
        every { it.ensureActive(userId) } returns Mono.empty()
    }

    private fun awaitDirectoryEmpty() {
        Flux.interval(Duration.ZERO, Duration.ofMillis(25))
            .map {
                Files.list(directory).use { files -> files.findAny().isEmpty }
            }
            .filter { it }
            .next()
            .timeout(Duration.ofSeconds(3))
            .block()
    }

    private fun awaitFileMissing(path: Path) {
        Flux.interval(Duration.ZERO, Duration.ofMillis(25))
            .filter { Files.notExists(path) }
            .next()
            .timeout(Duration.ofSeconds(3))
            .block()
    }

    companion object {
        private const val STRESS_PAGE_SIZE = 50
        private const val STRESS_RECORDS = 151
    }
}
