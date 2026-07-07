package com.duit.bill

import kotlinx.coroutines.flow.Flow
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface BillRepository : CoroutineCrudRepository<Bill, UUID> {
    fun findByOwnerUserId(ownerUserId: UUID): Flow<Bill>
}

interface BillItemRepository : CoroutineCrudRepository<BillItem, UUID> {
    fun findByBillIdOrderByCreatedAtAsc(billId: UUID): Flow<BillItem>
}
