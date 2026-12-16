package com.duit.receipt

import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import org.springframework.data.r2dbc.repository.Query
import java.util.UUID

interface ReceiptExtractionRepository : CoroutineCrudRepository<ReceiptExtraction, UUID> {
    suspend fun findByIdAndUserId(id: UUID, userId: UUID): ReceiptExtraction?

    @Query("SELECT * FROM receipt_extractions WHERE id = :id AND user_id = :userId FOR UPDATE")
    suspend fun findByIdAndUserIdForUpdate(id: UUID, userId: UUID): ReceiptExtraction?

    suspend fun findByTransactionIdAndUserId(transactionId: UUID, userId: UUID): ReceiptExtraction?

    suspend fun countByUserIdAndImageHash(userId: UUID, imageHash: String): Long
}
