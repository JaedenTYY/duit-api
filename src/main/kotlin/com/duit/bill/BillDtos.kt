package com.duit.bill

import java.time.Instant
import java.util.UUID

data class BillResponse(
    val id: UUID,
    val ownerUserId: UUID,
    val merchantName: String?,
    val totalAmount: String,
    val currency: String,
    val status: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val items: List<BillItemResponse>
)

data class BillItemResponse(
    val id: UUID,
    val billId: UUID,
    val name: String,
    val quantity: String,
    val unitPrice: String,
    val lineTotal: String,
    val createdAt: Instant
)

fun Bill.toResponse(items: List<BillItem>): BillResponse = BillResponse(
    id = requireNotNull(id) { "Persisted bill must have an ID" },
    ownerUserId = ownerUserId,
    merchantName = merchantName,
    totalAmount = totalAmount.toPlainString(),
    currency = currency,
    status = status,
    createdAt = createdAt,
    updatedAt = updatedAt,
    items = items.map(BillItem::toResponse)
)

private fun BillItem.toResponse(): BillItemResponse = BillItemResponse(
    id = requireNotNull(id) { "Persisted bill item must have an ID" },
    billId = billId,
    name = name,
    quantity = quantity.toPlainString(),
    unitPrice = unitPrice.toPlainString(),
    lineTotal = lineTotal.toPlainString(),
    createdAt = createdAt
)
