package com.duit.receipt

import java.math.BigDecimal
import java.time.LocalDateTime

data class ParsedReceipt(
    val merchant: String,
    val branch: String?,
    val brn: String?,
    val sstNo: String?,
    val date: LocalDateTime?,
    val receiptRef: String?,
    val lineItems: List<LineItem>,
    val discount: BigDecimal?,
    val subtotal: BigDecimal?,
    val serviceCharge: BigDecimal?,
    val sst: BigDecimal?,
    val rounding: BigDecimal?,
    val total: BigDecimal,
    val paymentMethod: String?,
    val currency: String = "MYR"
)

data class LineItem(
    val qty: Int,
    val code: String?,
    val description: String,
    val unitPrice: BigDecimal,
    val lineTotal: BigDecimal,
    val category: String? = null
)
