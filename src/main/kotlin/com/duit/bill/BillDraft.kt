package com.duit.bill

import java.math.BigDecimal

data class BillDraft(
    val merchantName: String?,
    val totalAmount: BigDecimal,
    val currency: String,
    val items: List<BillItemDraft>
)

data class BillItemDraft(
    val name: String,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val lineTotal: BigDecimal
)
