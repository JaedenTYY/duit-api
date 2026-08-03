package com.duit.privacy

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.Duration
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
            ExportProfile(userId, "person@example.test", "Person", "MYR", true, now, now)
        )
        every { repository.transactions(userId) } returns Flux.just(
            transaction("=Formula Merchant", now),
            transaction("Second Merchant", now.plusSeconds(1))
        )
        val emptyArray = mapper.createArrayNode()
        every { repository.receipts(userId) } returns Flux.just(
            ExportReceipt(UUID.randomUUID(), "pending", "high", mapper.createObjectNode(), "sensitive OCR", now, emptyArray)
        )
        every { repository.statements(userId) } returns Flux.just(
            ExportStatement(UUID.randomUUID(), "statement.pdf", "pending", now, null, emptyArray)
        )
        every { repository.gmailConnections(userId) } returns Flux.just(
            ExportGmailConnection("provider@example.test", "gmail.readonly", "connected", now, null, now)
        )
        every { repository.emailExtractions(userId) } returns Flux.empty()
        every { repository.bills(userId) } returns Flux.just(
            ExportBill(
                UUID.randomUUID(), "Bill", "active", "MYR", BigDecimal("10.0000"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("10.0000"), now.plusSeconds(3600),
                now, now, emptyArray, emptyArray, emptyArray
            )
        )
        every { repository.insights(userId) } returns Flux.empty()
        every { repository.anomalies(userId) } returns Flux.empty()
        every { repository.anomalyAlerts(userId) } returns Flux.empty()
        every { repository.merchantPreferences(userId) } returns Flux.empty()
        every { repository.paymentQrProfiles(userId) } returns Flux.just(
            ExportPaymentQrProfile(UUID.randomUUID(), "bank", "Primary", null, "sensitive-qr-payload", true, now)
        )
        val service = PrivacyExportService(
            repository,
            mapper,
            PrivacyProperties(exportRoot = directory.toString()),
            guard,
            Clock.fixed(now, ZoneOffset.UTC)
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
                "statement-imports.json",
                "gmail.json",
                "bills.json",
                "insights.json",
                "anomaly-data.json",
                "merchant-preferences.json",
                "payment-qr-profiles.json",
                "manifest.json"
            )
            names.filter { it.endsWith(".json") }.forEach { name ->
                mapper.readTree(zip.getInputStream(zip.getEntry(name)))
            }
            val csv = zip.getInputStream(zip.getEntry("transactions.csv")).bufferedReader().readText()
            assertThat(csv.lines()[1]).contains("'=Formula Merchant")
            assertThat(csv.indexOf("=Formula Merchant")).isLessThan(csv.indexOf("Second Merchant"))
            val manifest = mapper.readTree(zip.getInputStream(zip.getEntry("manifest.json")))
            assertThat(manifest.at("/schemaVersion").asInt()).isEqualTo(1)
            assertThat(manifest.at("/recordCounts/transactions").asLong()).isEqualTo(2)
            assertThat(manifest.at("/recordCounts/profile").asLong()).isEqualTo(1)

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

        service.delete(archive.path).block()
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
            Clock.systemUTC()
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
        every { repository.statements(userId) } returns Flux.empty()
        every { repository.gmailConnections(userId) } returns Flux.empty()
        every { repository.emailExtractions(userId) } returns Flux.empty()
        every { repository.bills(userId) } returns Flux.empty()
        every { repository.insights(userId) } returns Flux.empty()
        every { repository.anomalies(userId) } returns Flux.empty()
        every { repository.anomalyAlerts(userId) } returns Flux.empty()
        every { repository.merchantPreferences(userId) } returns Flux.empty()
        every { repository.paymentQrProfiles(userId) } returns Flux.empty()
        val service = PrivacyExportService(
            repository,
            jacksonObjectMapper().findAndRegisterModules(),
            PrivacyProperties(exportRoot = directory.toString(), maximumZipBytes = 1024),
            guard,
            Clock.fixed(now, ZoneOffset.UTC)
        )

        StepVerifier.create(service.create(userId))
            .expectError(PrivacyExportTooLargeException::class.java)
            .verify()

        Files.list(directory).use { files ->
            assertThat(files.toList()).isEmpty()
        }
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
}
