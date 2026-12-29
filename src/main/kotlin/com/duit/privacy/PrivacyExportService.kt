package com.duit.privacy

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferFactory
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class PrivacyExportArchive(val path: Path, val downloadName: String)

data class PrivacyExportManifest(
    val schemaVersion: Int,
    val generatedAtUtc: Instant,
    val applicationVersion: String,
    val applicationCommit: String,
    val files: List<String>,
    val recordCounts: Map<String, Long>,
    val interpretationNotes: List<String>,
    val knownExclusions: List<String>
)

@Service
class PrivacyExportService(
    private val repository: PrivacyExportRepository,
    private val objectMapper: ObjectMapper,
    private val properties: PrivacyProperties,
    private val deletionGuard: DeletionGuard,
    private val consents: ConsentService,
    private val clock: Clock,
    private val fileOperations: PrivacyExportFileOperations,
    private val metrics: PrivacyExportMetrics
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val activeFiles = Collections.synchronizedSet(mutableSetOf<Path>())

    fun create(userId: UUID): Mono<PrivacyExportArchive> = Mono.usingWhen(
        createContext().doOnNext { context -> activeFiles.add(context.path) },
        { context ->
            writeArchive(userId, context)
                .then(close(context))
                .thenReturn(PrivacyExportArchive(context.path, DOWNLOAD_NAME))
        },
        { Mono.empty<Void>() },
        { context, _ -> closeAndDelete(context) },
        { context -> closeAndDelete(context) }
    )

    fun streamAndDelete(
        archive: PrivacyExportArchive,
        bufferFactory: DataBufferFactory
    ): Flux<DataBuffer> = Flux.usingWhen(
        Mono.just(archive.path),
        { path ->
            DataBufferUtils.read(
                path,
                bufferFactory,
                properties.exportBufferSize,
                StandardOpenOption.READ
            )
        },
        ::delete,
        { path, _ -> delete(path) },
        ::delete
    )

    fun delete(path: Path): Mono<Void> = io {
        if (isOwnedExport(path)) fileOperations.deleteIfExists(path)
    }
        .onErrorResume { error ->
            if (isExpectedCleanupFailure(error)) {
                recordCleanupFailure()
                Mono.empty()
            } else {
                Mono.error(error)
            }
        }
        .doFinally { activeFiles.remove(path) }
        .then()

    fun cleanupStaleFiles(): Mono<Long> = io {
        val root = exportRoot()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return@io 0L
        val cutoff = clock.instant().minus(properties.staleExportAge)
        var deleted = 0L
        Files.newDirectoryStream(root, "$OWNED_PREFIX*$OWNED_SUFFIX").use { entries ->
            entries.forEach { path ->
                if (
                    path !in activeFiles &&
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                    Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)
                ) {
                    try {
                        if (fileOperations.deleteIfExists(path)) deleted++
                    } catch (_: IOException) {
                        recordCleanupFailure()
                    } catch (_: SecurityException) {
                        recordCleanupFailure()
                    }
                }
            }
        }
        deleted
    }

    @PreDestroy
    fun shutdownCleanup() {
        val files = synchronized(activeFiles) { activeFiles.toList() }
        files.forEach { path ->
            if (isOwnedExport(path)) {
                try {
                    fileOperations.deleteIfExists(path)
                } catch (_: IOException) {
                    recordCleanupFailure()
                } catch (_: SecurityException) {
                    recordCleanupFailure()
                }
            }
        }
        activeFiles.clear()
    }

    private fun writeArchive(userId: UUID, context: ZipContext): Mono<Void> {
        val counts = linkedMapOf<String, Long>()
        val files = mutableListOf<String>()
        fun <T : Any> array(name: String, records: Flux<T>): Mono<Void> =
            deletionGuard.ensureActive(userId)
                .then(writeJsonArray(context, name, records, counts, files))

        return deletionGuard.ensureActive(userId)
            .then(repository.profile(userId))
            .switchIfEmpty(Mono.error(PrivacyReauthenticationException()))
            .flatMap { profile ->
                writeJsonValue(context, PROFILE, profile, files)
                    .doOnSuccess { counts["profile"] = 1 }
            }
            .then(writeTransactions(context, userId, counts, files))
            .then(array(RECEIPTS, repository.receipts(userId)))
            .then(array(RECEIPT_ITEMS, repository.receiptItems(userId)))
            .then(array(STATEMENTS, repository.statements(userId)))
            .then(array(STATEMENT_ROWS, repository.statementRows(userId)))
            .then(writeGmail(context, userId, counts, files))
            .then(array(BILLS, repository.bills(userId)))
            .then(array(BILL_ITEMS, repository.billItems(userId)))
            .then(array(BILL_PARTICIPANTS, repository.billParticipants(userId)))
            .then(array(BILL_ITEM_CLAIMS, repository.billItemClaims(userId)))
            .then(array(SPLIT_GROUPS, repository.splitGroups(userId)))
            .then(array(SPLIT_GROUP_MEMBERS, repository.splitGroupMembers(userId)))
            .then(array(SPLIT_GROUP_PAYMENTS, repository.splitGroupPayments(userId)))
            .then(array(INSIGHTS, repository.insights(userId)))
            .then(writeAnomalyData(context, userId, counts, files))
            .then(array(PREFERENCES, repository.merchantPreferences(userId)))
            .then(array(PAYMENT_QR, repository.paymentQrProfiles(userId)))
            .then(array(PRIVACY_ACTIVITY, consents.activity(userId)))
            .then(deletionGuard.ensureActive(userId))
            .then(Mono.defer {
                val manifest = PrivacyExportManifest(
                    schemaVersion = 3,
                    generatedAtUtc = clock.instant(),
                    applicationVersion = properties.applicationVersion,
                    applicationCommit = properties.applicationCommit,
                    files = files.toList() + MANIFEST,
                    recordCounts = counts.toMap(),
                    interpretationNotes = listOf(
                        "Timestamps are UTC ISO-8601 values.",
                        "Money uses exact decimal values and each record's stated currency; amountMyr is the stored MYR interpretation."
                    ),
                    knownExclusions = listOf(
                        "Passwords, access and refresh tokens, CSRF values, OAuth credentials, provider secrets and Redis data.",
                        "Bill share and participant tokens.",
                        "Internal anomaly feature snapshots and serialized anomaly model state.",
                        "Shared category, merchant, embedding and baseline catalogue data not owned by this account.",
                        "Provider-side and backup copies are outside this archive."
                    )
                )
                writeJsonValue(context, MANIFEST, manifest, files)
            })
    }

    private fun writeGmail(
        context: ZipContext,
        userId: UUID,
        counts: MutableMap<String, Long>,
        files: MutableList<String>
    ): Mono<Void> {
        val connectionCount = AtomicLong()
        val extractionCount = AtomicLong()
        return openEntry(context, GMAIL)
            .then(write(context, "{\"connections\":["))
            .then(writeRecords(context, repository.gmailConnections(userId), connectionCount))
            .then(write(context, "],\"extractions\":["))
            .then(writeRecords(context, repository.emailExtractions(userId), extractionCount))
            .then(write(context, "]}"))
            .then(closeEntry(context))
            .doOnSuccess {
                counts["gmailConnections"] = connectionCount.get()
                counts["emailExtractions"] = extractionCount.get()
                files.add(GMAIL)
            }
    }

    private fun writeTransactions(
        context: ZipContext,
        userId: UUID,
        counts: MutableMap<String, Long>,
        files: MutableList<String>
    ): Mono<Void> {
        val count = AtomicLong()
        return openEntry(context, TRANSACTIONS)
            .then(write(context, TRANSACTION_HEADER))
            .then(repository.transactions(userId).concatMap { transaction ->
                io {
                    context.zip.write(
                        CsvSecurity.row(
                            transaction.amount.toPlainString(),
                            transaction.currency,
                            transaction.amountMyr.toPlainString(),
                            transaction.fxRate.toPlainString(),
                            transaction.merchant,
                            transaction.category,
                            transaction.description,
                            transaction.source,
                            transaction.occurredAt.toString(),
                            transaction.createdAt.toString()
                        ).toByteArray(StandardCharsets.UTF_8)
                    )
                    count.incrementAndGet()
                }
            }.then())
            .then(closeEntry(context))
            .doOnSuccess {
                counts["transactions"] = count.get()
                files.add(TRANSACTIONS)
            }
    }

    private fun writeAnomalyData(
        context: ZipContext,
        userId: UUID,
        counts: MutableMap<String, Long>,
        files: MutableList<String>
    ): Mono<Void> {
        val resultCount = AtomicLong()
        val alertCount = AtomicLong()
        return openEntry(context, ANOMALIES)
            .then(write(context, "{\"results\":["))
            .then(writeRecords(context, repository.anomalies(userId), resultCount))
            .then(write(context, "],\"alerts\":["))
            .then(writeRecords(context, repository.anomalyAlerts(userId), alertCount))
            .then(write(context, "]}"))
            .then(closeEntry(context))
            .doOnSuccess {
                counts["anomalyResults"] = resultCount.get()
                counts["anomalyAlerts"] = alertCount.get()
                files.add(ANOMALIES)
            }
    }

    private fun <T : Any> writeJsonArray(
        context: ZipContext,
        name: String,
        records: Flux<T>,
        counts: MutableMap<String, Long>,
        files: MutableList<String>
    ): Mono<Void> {
        val count = AtomicLong()
        return openEntry(context, name)
            .then(write(context, "["))
            .then(writeRecords(context, records, count))
            .then(write(context, "]"))
            .then(closeEntry(context))
            .doOnSuccess {
                counts[name.substringBefore('.')] = count.get()
                files.add(name)
            }
    }

    private fun <T : Any> writeRecords(
        context: ZipContext,
        records: Flux<T>,
        count: AtomicLong
    ): Mono<Void> {
        val first = AtomicBoolean(true)
        return records.concatMap { record ->
            io {
                if (!first.getAndSet(false)) context.zip.write(COMMA)
                context.zip.write(objectMapper.writeValueAsBytes(record))
                count.incrementAndGet()
            }
        }.then()
    }

    private fun writeJsonValue(
        context: ZipContext,
        name: String,
        value: Any,
        files: MutableList<String>
    ): Mono<Void> = openEntry(context, name)
        .then(io { context.zip.write(objectMapper.writeValueAsBytes(value)) })
        .then(closeEntry(context))
        .doOnSuccess { files.add(name) }

    private fun openEntry(context: ZipContext, name: String): Mono<Void> = io {
        ZipEntrySecurity.requireSafe(name)
        context.zip.putNextEntry(ZipEntry(name).apply { time = 0L })
    }.then()

    private fun closeEntry(context: ZipContext): Mono<Void> = io { context.zip.closeEntry() }.then()
    private fun write(context: ZipContext, value: String): Mono<Void> =
        io { context.zip.write(value.toByteArray(StandardCharsets.UTF_8)) }.then()

    private fun createContext(): Mono<ZipContext> = io {
        val root = exportRoot()
        Files.createDirectories(root)
        require(!Files.isSymbolicLink(root)) { "Privacy export root must not be a symbolic link" }
        setDirectoryOwnerOnly(root)
        var path: Path? = null
        var output: OutputStream? = null
        try {
            path = Files.createTempFile(root, OWNED_PREFIX, OWNED_SUFFIX).normalize()
            require(path.parent == root && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                "Invalid privacy export path"
            }
            setOwnerOnly(path)
            output = Files.newOutputStream(path, StandardOpenOption.WRITE)
            val limited = MaximumSizeOutputStream(output, properties.maximumZipBytes)
            ZipContext(path, ZipOutputStream(limited)).also { output = null }
        } catch (error: Throwable) {
            runCatching { output?.close() }
            path?.let { created ->
                try {
                    fileOperations.deleteIfExists(created)
                } catch (_: IOException) {
                    recordCleanupFailure()
                } catch (_: SecurityException) {
                    recordCleanupFailure()
                }
            }
            throw error
        }
    }

    private fun close(context: ZipContext): Mono<Void> = io { context.zip.close() }.then()

    private fun closeAndDelete(context: ZipContext): Mono<Void> =
        close(context)
            .onErrorResume { Mono.empty() }
            .then(delete(context.path))

    private fun exportRoot(): Path = Path.of(properties.exportRoot).toAbsolutePath().normalize()

    private fun isOwnedExport(path: Path): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        val name = normalized.fileName?.toString().orEmpty()
        return normalized.parent == exportRoot() && name.startsWith(OWNED_PREFIX) &&
            name.endsWith(OWNED_SUFFIX) && Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)
    }

    private fun setOwnerOnly(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                path,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            )
        }
    }

    private fun setDirectoryOwnerOnly(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                path,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
                )
            )
        }
    }

    private fun recordCleanupFailure() {
        metrics.cleanupFailed()
        logger.warn("privacy export temporary file cleanup failed")
    }

    private fun isExpectedCleanupFailure(error: Throwable): Boolean =
        error is IOException || error is SecurityException

    private fun <T : Any> io(block: () -> T): Mono<T> = Mono.fromCallable(block).subscribeOn(Schedulers.boundedElastic())

    private data class ZipContext(val path: Path, val zip: ZipOutputStream)

    companion object {
        const val DOWNLOAD_NAME = "duit-personal-data.zip"
        private const val OWNED_PREFIX = "duit-privacy-"
        private const val OWNED_SUFFIX = ".zip"
        private const val PROFILE = "profile.json"
        private const val TRANSACTIONS = "transactions.csv"
        private const val RECEIPTS = "receipts.json"
        private const val RECEIPT_ITEMS = "receipt-items.json"
        private const val STATEMENTS = "statement-imports.json"
        private const val STATEMENT_ROWS = "statement-rows.json"
        private const val GMAIL = "gmail.json"
        private const val BILLS = "bills.json"
        private const val BILL_ITEMS = "bill-items.json"
        private const val BILL_PARTICIPANTS = "bill-participants.json"
        private const val BILL_ITEM_CLAIMS = "bill-item-claims.json"
        private const val SPLIT_GROUPS = "split-groups.json"
        private const val SPLIT_GROUP_MEMBERS = "split-group-members.json"
        private const val SPLIT_GROUP_PAYMENTS = "split-group-payments.json"
        private const val INSIGHTS = "insights.json"
        private const val ANOMALIES = "anomaly-data.json"
        private const val PREFERENCES = "merchant-preferences.json"
        private const val PAYMENT_QR = "payment-qr-profiles.json"
        private const val PRIVACY_ACTIVITY = "privacy-activity.json"
        private const val MANIFEST = "manifest.json"
        private val COMMA = byteArrayOf(','.code.toByte())
        private const val TRANSACTION_HEADER =
            "amount,currency,amountMyr,fxRate,merchant,category,description,source,occurredAt,createdAt\n"
    }
}

object ZipEntrySecurity {
    private val SAFE_ENTRY = Regex("^[a-z0-9-]+\\.(json|csv)$")

    fun requireSafe(name: String) {
        require(SAFE_ENTRY.matches(name)) { "Unsafe ZIP entry name" }
    }
}

object CsvSecurity {
    private val FORMULA_PREFIXES = setOf('=', '+', '-', '@', '\t', '\r')

    fun protect(value: String): String =
        if (value.firstOrNull() in FORMULA_PREFIXES) "'$value" else value

    fun row(vararg values: Any?): String = values.joinToString(",") { value ->
        val protected = protect(value?.toString().orEmpty())
        "\"${protected.replace("\"", "\"\"")}\""
    } + "\n"
}

private class MaximumSizeOutputStream(
    delegate: OutputStream,
    private val maximumBytes: Long
) : FilterOutputStream(delegate) {
    private var written = 0L

    override fun write(value: Int) {
        reserve(1)
        out.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        reserve(length)
        out.write(bytes, offset, length)
    }

    private fun reserve(length: Int) {
        if (written > maximumBytes - length) throw PrivacyExportTooLargeException()
        written += length
    }
}
