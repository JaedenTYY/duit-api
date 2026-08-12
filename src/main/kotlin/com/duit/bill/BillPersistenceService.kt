package com.duit.bill

import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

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
        val savedItems = billItemRepository.saveAll(items.map {
            BillItem(
                billId = billId,
                name = it.name,
                quantity = it.quantity,
                unitPrice = it.unitPrice,
                lineTotal = it.lineTotal
            )
        }).toList()
        return PersistedBill(savedBill, savedItems)
    }
}
