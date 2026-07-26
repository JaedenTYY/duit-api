package com.duit.merchant

import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class UserMerchantCategoryPreferenceRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun findByUserIdAndMerchantId(
        userId: UUID,
        merchantId: UUID
    ): UserMerchantCategoryPreference? = databaseClient.sql(
        """
        SELECT user_id, merchant_id, category_id, source, created_at, updated_at
        FROM user_merchant_category_preferences
        WHERE user_id = :userId AND merchant_id = :merchantId
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("merchantId", merchantId)
        .map { row, _ -> row.toPreference() }
        .one()
        .awaitSingleOrNull()

    suspend fun upsert(
        userId: UUID,
        merchantId: UUID,
        categoryId: UUID,
        source: UserMerchantCategoryPreferenceSource
    ): UserMerchantCategoryPreference = databaseClient.sql(
        """
        INSERT INTO user_merchant_category_preferences (
            user_id, merchant_id, category_id, source
        ) VALUES (
            :userId, :merchantId, :categoryId, :source
        )
        ON CONFLICT (user_id, merchant_id)
        DO UPDATE SET
            category_id = EXCLUDED.category_id,
            source = EXCLUDED.source,
            updated_at = NOW()
        RETURNING user_id, merchant_id, category_id, source, created_at, updated_at
        """.trimIndent()
    )
        .bind("userId", userId)
        .bind("merchantId", merchantId)
        .bind("categoryId", categoryId)
        .bind("source", source.name)
        .map { row, _ -> row.toPreference() }
        .one()
        .awaitSingle()

    suspend fun deleteByUserIdAndMerchantId(userId: UUID, merchantId: UUID): Long =
        databaseClient.sql(
            """
            DELETE FROM user_merchant_category_preferences
            WHERE user_id = :userId AND merchant_id = :merchantId
            """.trimIndent()
        )
            .bind("userId", userId)
            .bind("merchantId", merchantId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()

    private fun io.r2dbc.spi.Row.toPreference() = UserMerchantCategoryPreference(
        userId = requireNotNull(get("user_id", UUID::class.java)),
        merchantId = requireNotNull(get("merchant_id", UUID::class.java)),
        categoryId = requireNotNull(get("category_id", UUID::class.java)),
        source = UserMerchantCategoryPreferenceSource.valueOf(
            requireNotNull(get("source", String::class.java))
        ),
        createdAt = requireNotNull(get("created_at", java.time.Instant::class.java)),
        updatedAt = requireNotNull(get("updated_at", java.time.Instant::class.java))
    )
}
