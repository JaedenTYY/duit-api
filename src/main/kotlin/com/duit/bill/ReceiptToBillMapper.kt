package com.duit.bill

import com.duit.receipt.ParsedReceipt
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

@Component
class ReceiptToBillMapper {
    fun map(receipt: ParsedReceipt): BillDraft {
        require(receipt.total >= BigDecimal.ZERO) {
            "Receipt total must not be negative"
        }
        require(receipt.lineItems.isNotEmpty()) {
            "Receipt must contain at least one line item"
        }
        val currency = receipt.currency.uppercase(Locale.ROOT)
        require(currency in SUPPORTED_CURRENCIES) {
            "Receipt currency is unsupported: ${receipt.currency}"
        }

        val items = receipt.lineItems.mapIndexed { index, lineItem ->
            val itemNumber = index + 1
            val quantity = lineItem.qty.toBigDecimal()
            val unitPrice = lineItem.unitPrice.money()
            val lineTotal = lineItem.lineTotal.money()

            require(lineItem.description.isNotBlank()) {
                "Receipt line item $itemNumber must have a description"
            }
            require(quantity > BigDecimal.ZERO) {
                "Receipt line item $itemNumber must have a positive quantity"
            }
            require(unitPrice >= BigDecimal.ZERO) {
                "Receipt line item $itemNumber must not have a negative unit price"
            }
            require(lineTotal >= BigDecimal.ZERO) {
                "Receipt line item $itemNumber must not have a negative line total"
            }

            val calculatedTotal = quantity.multiply(unitPrice)
            require(calculatedTotal.subtract(lineTotal).abs() <= LINE_TOTAL_TOLERANCE) {
                "Receipt line item $itemNumber total is inconsistent with quantity and unit price"
            }

            BillItemDraft(
                name = lineItem.description.trim(),
                quantity = quantity,
                unitPrice = unitPrice,
                lineTotal = lineTotal
            )
        }

        return BillDraft(
            merchantName = receipt.merchant.trim().ifBlank { null },
            totalAmount = receipt.total.money(),
            currency = currency,
            items = items
        )
    }

    private fun BigDecimal.money(): BigDecimal = setScale(MONEY_SCALE, RoundingMode.HALF_UP)

    private companion object {
        const val MONEY_SCALE = 4
        val LINE_TOTAL_TOLERANCE: BigDecimal = BigDecimal("0.01")
        val SUPPORTED_CURRENCIES = setOf("MYR", "SGD", "IDR", "USD", "THB")
    }
}
