package com.duit.integrity

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.ValidatedConversion
import com.duit.merchant.MerchantCanonicalizer
import com.duit.transaction.CreateTransactionRequest
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

data class NormalizedManualTransactionCommand(
    val conversion: ValidatedConversion,
    val merchantDisplayName: String?,
    val merchantCanonical: String?,
    val categoryId: UUID?,
    val description: String?,
    val occurredAt: Instant,
    val rememberMerchantCategory: Boolean
)

@Component
class ManualTransactionCommandPolicy(
    private val merchantCanonicalizer: MerchantCanonicalizer
) {
    fun normalize(request: CreateTransactionRequest): NormalizedManualTransactionCommand {
        val merchant = request.merchantName?.let(merchantCanonicalizer::validate)
        return NormalizedManualTransactionCommand(
            conversion = FinancialDecimalPolicy.conversion(request.amount, request.currency, request.fxRate),
            merchantDisplayName = merchant?.displayName,
            merchantCanonical = merchant?.canonical,
            categoryId = request.categoryId,
            description = request.description,
            occurredAt = request.occurredAt,
            rememberMerchantCategory = request.rememberMerchantCategory
        )
    }

    fun requestHash(command: NormalizedManualTransactionCommand): String {
        val canonical = buildString {
            field(OPERATION)
            field(command.conversion.amount.toPlainString())
            field(command.conversion.currency.name)
            field(command.conversion.fxRate.toPlainString())
            field(command.merchantCanonical)
            field(command.categoryId?.toString())
            field(command.description)
            field(command.occurredAt.toString())
            field(command.rememberMerchantCategory.toString())
        }
        return sha256(canonical)
    }

    fun keyHash(rawKey: String): String {
        if (!KEY_PATTERN.matches(rawKey)) throw InvalidIdempotencyKeyException()
        return sha256(rawKey)
    }

    private fun StringBuilder.field(value: String?) {
        if (value == null) append("-1:")
        else append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
        append('|')
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        const val OPERATION = "transaction.create.v1"
        private val KEY_PATTERN = Regex("^[A-Za-z0-9._:-]{1,128}$")
    }
}

class InvalidIdempotencyKeyException : RuntimeException("Invalid idempotency key")
class IdempotencyConflictException : RuntimeException("Idempotency key was used for a different request")
class IdempotencyInProgressException : RuntimeException("Idempotent operation is still in progress")

