package com.duit.financial

import com.duit.transaction.CreateTransactionRequest
import com.duit.transaction.TransactionResponse
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class DecimalApiContractTest {
    private val objectMapper = jacksonObjectMapper().findAndRegisterModules()

    @Test
    fun `request accepts and preserves an exact decimal string`() {
        val request = objectMapper.readValue<CreateTransactionRequest>(
            """
            {
              "amount":"12.3400",
              "currency":"MYR",
              "categoryId":null,
              "description":null,
              "occurredAt":"2026-07-01T00:00:00Z",
              "fxRate":"1.000000",
              "merchantName":null
            }
            """.trimIndent()
        )

        assertEquals("12.3400", request.amount)
        assertEquals("1.000000", request.fxRate)
    }

    @Test
    fun `request rejects a JSON number for authoritative money`() {
        assertThrows(MismatchedInputException::class.java) {
            objectMapper.readValue<CreateTransactionRequest>(
                """
                {
                  "amount":12.34,
                  "currency":"MYR",
                  "categoryId":null,
                  "description":null,
                  "occurredAt":"2026-07-01T00:00:00Z",
                  "fxRate":null,
                  "merchantName":null
                }
                """.trimIndent()
            )
        }
    }

    @Test
    fun `request rejects exponent syntax for authoritative money strings`() {
        val request = objectMapper.readValue<CreateTransactionRequest>(
            """
            {
              "amount":"1e3",
              "currency":"MYR",
              "categoryId":null,
              "description":null,
              "occurredAt":"2026-07-01T00:00:00Z",
              "fxRate":null,
              "merchantName":null
            }
            """.trimIndent()
        )

        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.parseAmount(request.amount)
        }
    }

    @Test
    fun `response serializes authoritative money without numeric coercion`() {
        val response = TransactionResponse(
            id = UUID.randomUUID(),
            userId = UUID.randomUUID(),
            amount = "12.3400",
            currency = "MYR",
            amountMyr = "12.3400",
            fxRate = "1.000000",
            merchantId = null,
            merchantName = null,
            categoryId = null,
            categoryName = null,
            categoryIcon = null,
            categoryColor = null,
            description = null,
            source = "manual",
            occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
            createdAt = Instant.parse("2026-07-01T00:00:00Z")
        )
        val tree = objectMapper.readTree(objectMapper.writeValueAsString(response))

        assertEquals(true, tree["amount"].isTextual)
        assertEquals("12.3400", tree["amount"].asText())
        assertEquals("1.000000", tree["fxRate"].asText())
    }
}
