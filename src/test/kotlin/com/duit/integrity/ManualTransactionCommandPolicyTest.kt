package com.duit.integrity

import com.duit.merchant.MerchantCanonicalizer
import com.duit.transaction.CreateTransactionRequest
import com.duit.transaction.ManualTransactionCommandPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ManualTransactionCommandPolicyTest {
    private val policy = ManualTransactionCommandPolicy(MerchantCanonicalizer())
    private val keyPolicy = IdempotencyKeyPolicy()

    @Test
    fun `equivalent normalized MYR commands have one canonical fingerprint`() {
        val omittedRate = policy.normalize(request(amount = "12.34", currency = "myr", fxRate = null))
        val explicitRate = policy.normalize(request(amount = "12.3400", currency = " MYR ", fxRate = "1.000000"))

        assertEquals(policy.requestHash(omittedRate), policy.requestHash(explicitRate))
        assertEquals("12.3400", omittedRate.conversion.amount.toPlainString())
        assertEquals("1.000000", omittedRate.conversion.fxRate.toPlainString())
    }

    @Test
    fun `fixed field framing distinguishes semantic changes and null from empty`() {
        val base = policy.normalize(request(description = null))
        val changedAmount = policy.normalize(request(amount = "12.3500", description = null))
        val emptyDescription = policy.normalize(request(description = ""))

        assertNotEquals(policy.requestHash(base), policy.requestHash(changedAmount))
        assertNotEquals(policy.requestHash(base), policy.requestHash(emptyDescription))
    }

    @Test
    fun `idempotency key syntax is bounded and only the hash is returned`() {
        val raw = "Client_operation:1.2-3"
        val hash = keyPolicy.keyHash(raw)

        assertEquals(64, hash.length)
        assertNotEquals(raw, hash)
        listOf("", "a".repeat(129), "contains space", "unicode-💰").forEach { invalid ->
            assertThrows(InvalidIdempotencyKeyException::class.java) { keyPolicy.keyHash(invalid) }
        }
        keyPolicy.keyHash("a")
        keyPolicy.keyHash("a".repeat(128))
    }

    private fun request(
        amount: String = "12.3400",
        currency: String = "MYR",
        fxRate: String? = null,
        description: String? = "fixture"
    ) = CreateTransactionRequest(
        amount = amount,
        currency = currency,
        categoryId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
        description = description,
        occurredAt = Instant.parse("2026-08-11T00:00:00Z"),
        fxRate = fxRate,
        merchantName = " Café 123 ",
        rememberMerchantCategory = true
    )
}
