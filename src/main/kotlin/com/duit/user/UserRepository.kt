package com.duit.user

import kotlinx.coroutines.flow.Flow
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

    @Modifying
    @Query(
        "UPDATE users SET email_confirmed_at = NOW(), approved_at = CASE WHEN :approve THEN COALESCE(approved_at, NOW()) ELSE approved_at END, " +
            "updated_at = NOW() WHERE id = :id AND email_confirmed_at IS NULL AND is_active"
    )
    suspend fun confirmEmail(id: UUID, approve: Boolean): Long

    @Query("SELECT * FROM users WHERE approved_at IS NULL AND is_active ORDER BY email_confirmed_at IS NULL, created_at LIMIT 200")
    fun findWaiting(): Flow<User>

    @Modifying
    @Query("UPDATE users SET approved_at = NOW(), updated_at = NOW() WHERE id = :id AND approved_at IS NULL AND is_active")
    suspend fun approve(id: UUID): Long

    @Modifying
    @Query("DELETE FROM users WHERE id = :id AND approved_at IS NULL")
    suspend fun deleteWaiting(id: UUID): Long
}
