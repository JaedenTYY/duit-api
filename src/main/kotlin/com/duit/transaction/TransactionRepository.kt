package com.duit.transaction

import kotlinx.coroutines.flow.Flow
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.time.Instant
import java.util.UUID

interface TransactionRepository : CoroutineCrudRepository<Transaction, UUID> {

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdFirstPage(userId: UUID, limit: Int): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND (occurred_at < :cursor OR (occurred_at = :cursor AND id < :cursorId)) 
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdCursor(userId: UUID, cursor: Instant, cursorId: UUID, limit: Int): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND category_id = :categoryId
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdAndCategoryFirstPage(userId: UUID, categoryId: UUID, limit: Int): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND category_id = :categoryId
        AND (occurred_at < :cursor OR (occurred_at = :cursor AND id < :cursorId)) 
        ORDER BY occurred_at DESC, id DESC 
        LIMIT :limit
    """)
    fun findByUserIdAndCategoryCursor(
        userId: UUID,
        categoryId: UUID,
        cursor: Instant,
        cursorId: UUID,
        limit: Int
    ): Flow<Transaction>

    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND occurred_at >= :from 
        AND occurred_at < :to
        ORDER BY occurred_at DESC
    """)
    fun findByUserIdInRange(userId: UUID, from: Instant, to: Instant): Flow<Transaction>

    suspend fun findByIdAndUserId(id: UUID, userId: UUID): Transaction?
}
