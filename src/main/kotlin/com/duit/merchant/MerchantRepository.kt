package com.duit.merchant

import kotlinx.coroutines.flow.Flow
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface MerchantRepository : CoroutineCrudRepository<Merchant, UUID> {
    suspend fun findByCanonical(canonical: String): Merchant?

    @Query("SELECT * FROM merchants WHERE canonical LIKE :pattern LIMIT 5")
    fun searchByCanonicalPattern(pattern: String): Flow<Merchant>
}
