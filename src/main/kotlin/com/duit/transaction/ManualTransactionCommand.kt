package com.duit.transaction

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.ValidatedConversion
import com.duit.merchant.MerchantCanonicalizer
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
    }
}
