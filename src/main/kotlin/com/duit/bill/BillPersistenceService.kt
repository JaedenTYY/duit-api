package com.duit.bill

import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

data class PersistedBill(val bill: Bill, val items: List<BillItem>)
data class NewBillItem(
    val name: String,
    val quantity: java.math.BigDecimal,
    val unitPrice: java.math.BigDecimal,
    val lineTotal: java.math.BigDecimal
)

@Service
class BillPersistenceService(
    private val billRepository: BillRepository,
    private val billItemRepository: BillItemRepository
) {
    @Transactional
    suspend fun persist(bill: Bill, items: List<NewBillItem>): PersistedBill {
        val savedBill = billRepository.save(bill)
        val billId = requireNotNull(savedBill.id)
        val now = Instant.now()
        val savedItems = billItemRepository.saveAll(items.mapIndexed { index, item ->
            BillItem(
                billId = billId,
                name = item.name,
                quantity = item.quantity,
                unitPrice = item.unitPrice,
                lineTotal = item.lineTotal,
                // A microsecond apart, the smallest step Postgres stores, so the lines keep the receipt's order.
                createdAt = now.plusNanos(index * 1_000L)
            )
        }).toList()
        return PersistedBill(savedBill, savedItems)
    }
}
