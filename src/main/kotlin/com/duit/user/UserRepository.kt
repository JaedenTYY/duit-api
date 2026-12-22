package com.duit.user

import org.springframework.data.r2dbc.repository.Modifying
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface UserRepository : CoroutineCrudRepository<User, UUID> {
    suspend fun findByEmail(email: String): User?
    suspend fun existsByEmail(email: String): Boolean

    @Modifying
    @Query("UPDATE users SET preferred_currency = :currency, updated_at = NOW() WHERE id = :id AND is_active")
    suspend fun updatePreferredCurrency(id: UUID, currency: String): Long

    @Modifying
    @Query("UPDATE users SET password_hash = :newHash, updated_at = NOW() WHERE id = :id AND password_hash = :oldHash AND is_active")
    suspend fun replacePassword(id: UUID, oldHash: String, newHash: String): Long
}
