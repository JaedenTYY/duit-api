package com.duit.bill

import com.duit.receipt.LineItem
import com.duit.receipt.ParsedReceipt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class ReceiptToBillMapperTest {
    private val mapper = ReceiptToBillMapper()

    @Test
    fun `maps a normal multi-item receipt`() {
        val receipt = receipt(
            merchant = "  Kedai Makan  ",
            total = "25.50",
            currency = "sgd",
            lineItems = listOf(
                item(qty = 2, description = "Nasi Lemak", unitPrice = "8.00", lineTotal = "16.00"),
                item(qty = 1, description = "Teh Tarik", unitPrice = "9.50", lineTotal = "9.50")
            )
        )

        val result = mapper.map(receipt)

        assertEquals("Kedai Makan", result.merchantName)
        assertEquals(BigDecimal("25.5000"), result.totalAmount)
        assertEquals("SGD", result.currency)
        assertEquals(2, result.items.size)
        assertEquals(BigDecimal("2"), result.items[0].quantity)
        assertEquals(BigDecimal("8.0000"), result.items[0].unitPrice)
        assertEquals(BigDecimal("16.0000"), result.items[0].lineTotal)
    }

    @Test
    fun `maps a one-item receipt and normalizes a blank merchant`() {
        val receipt = receipt(
            merchant = " ",
            total = "12",
            lineItems = listOf(
                item(qty = 1, description = "Coffee", unitPrice = "12", lineTotal = "12")
            )
        )

        val result = mapper.map(receipt)

        assertNull(result.merchantName)
        assertEquals(BigDecimal("12.0000"), result.totalAmount)
        assertEquals("MYR", result.currency)
        assertEquals(listOf("Coffee"), result.items.map { it.name })
    }

    @Test
    fun `rejects a malformed line item instead of silently dropping it`() {
        val receipt = receipt(
            total = "10",
            lineItems = listOf(
                item(qty = 2, description = "OCR partial line", unitPrice = "5", lineTotal = "8")
            )
        )

        val error = assertThrows(IllegalArgumentException::class.java) {
            mapper.map(receipt)
        }

        assertEquals(
            "Receipt line item 1 total is inconsistent with quantity and unit price",
            error.message
        )
    }

    @Test
    fun `rejects a currency unsupported by transaction creation`() {
        val receipt = receipt(
            total = "10",
            currency = "EUR",
            lineItems = listOf(
                item(qty = 1, description = "Item", unitPrice = "10", lineTotal = "10")
            )
        )

        val error = assertThrows(IllegalArgumentException::class.java) {
            mapper.map(receipt)
        }

        assertEquals("Receipt currency is unsupported: EUR", error.message)
    }

    private fun receipt(
        merchant: String = "Merchant",
        total: String,
        currency: String = "MYR",
        lineItems: List<LineItem>
    ) = ParsedReceipt(
        merchant = merchant,
        branch = null,
        brn = null,
        sstNo = null,
        date = null,
        receiptRef = null,
        lineItems = lineItems,
        discount = null,
        subtotal = null,
        serviceCharge = null,
        sst = null,
        rounding = null,
        total = BigDecimal(total),
        paymentMethod = null,
        currency = currency
    )

    private fun item(
        qty: Int,
        description: String,
        unitPrice: String,
        lineTotal: String
    ) = LineItem(
        qty = qty,
        code = null,
        description = description,
        unitPrice = BigDecimal(unitPrice),
        lineTotal = BigDecimal(lineTotal)
    )
}
