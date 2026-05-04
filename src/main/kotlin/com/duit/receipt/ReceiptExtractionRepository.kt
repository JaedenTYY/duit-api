package com.duit.receipt

import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface ReceiptExtractionRepository : CoroutineCrudRepository<ReceiptExtraction, UUID> {
    suspend fun findByIdAndUserId(id: UUID, userId: UUID): ReceiptExtraction?
}
