package com.duit.receipt

import kotlinx.coroutines.flow.Flow
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface ReceiptItemRepository : CoroutineCrudRepository<ReceiptItem, UUID> {
    fun findByReceiptExtractionIdOrderByCreatedAtAsc(receiptExtractionId: UUID): Flow<ReceiptItem>
}
