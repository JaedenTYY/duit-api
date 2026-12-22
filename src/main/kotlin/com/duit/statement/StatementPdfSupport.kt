package com.duit.statement

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.security.MessageDigest

@Component
class StatementPdfValidator {
    fun validate(fileName: String, contentType: String?, bytes: ByteArray) {
        if (!fileName.lowercase().endsWith(".pdf")) {
            throw StatementValidationException("Only PDF bank statements are supported")
        }
        if (contentType != null && contentType != "application/pdf") {
            throw StatementValidationException("Statement content type must be application/pdf")
        }
        if (bytes.isEmpty()) {
            throw StatementValidationException("Uploaded PDF is empty")
        }
        if (bytes.size > MAX_PDF_BYTES) {
            throw StatementValidationException("PDF must not exceed 10 MB")
        }
        if (bytes.size < PDF_SIGNATURE.size ||
            !bytes.copyOfRange(0, PDF_SIGNATURE.size).contentEquals(PDF_SIGNATURE)
        ) {
            throw StatementValidationException("This file isn't a PDF. Download the statement as a PDF from your online banking.")
        }
    }

    companion object {
        const val MAX_PDF_BYTES = 10 * 1024 * 1024
        private val PDF_SIGNATURE = "%PDF-".toByteArray(Charsets.US_ASCII)
    }
}

@Component
class PdfStatementTextExtractor {
    fun extract(bytes: ByteArray): Mono<String> =
        Mono.fromCallable {
            Loader.loadPDF(bytes).use { document ->
                PDFTextStripper().getText(document).trim()
            }
        }.subscribeOn(Schedulers.boundedElastic())
            .onErrorMap {
                StatementValidationException("This PDF couldn't be opened. If it needs a password, download a copy without one from your online banking.")
            }
}

@Component
class StatementHashingService {
    fun fileHash(bytes: ByteArray): String = sha256(bytes)

    fun rowHash(row: StatementDraftRow): String {
        val canonical = listOf(
            row.occurredAt.toString(),
            normalize(row.description),
            normalize(row.merchantName),
            row.amount.stripTrailingZeros().toPlainString(),
            row.currency.uppercase(),
            row.direction.name
        ).joinToString("|")
        return sha256(canonical.toByteArray(Charsets.UTF_8))
    }

    fun deduplicate(rows: List<StatementDraftRow>): List<StatementDraftRow> =
        rows.distinctBy(::rowHash)

    private fun normalize(value: String): String =
        value.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
