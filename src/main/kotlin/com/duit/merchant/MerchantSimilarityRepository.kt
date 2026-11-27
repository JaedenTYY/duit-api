package com.duit.merchant

import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitOneOrNull
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class MerchantSimilarityRepository(
    private val databaseClient: DatabaseClient
) {
    suspend fun findNearestCategorisedMerchant(
        embedding: List<Float>,
        excludedMerchantId: UUID? = null
    ): MerchantSimilarityResult? {
        EmbeddingVector.validate(embedding)
        val vectorString = "[${embedding.joinToString(",")}]"

        // Use vector_cosine_ops (<=>) for cosine distance
        val exclusionClause = if (excludedMerchantId == null) "" else "AND id <> :excludedMerchantId"
        val sql = """
            SELECT id, name, category_id,
                   1 - (embedding <=> :vector::vector) AS similarity
            FROM merchants
            WHERE embedding IS NOT NULL
              AND category_id IS NOT NULL
              $exclusionClause
            -- Ordering by the similarity expression deliberately uses pgvector's exact
            -- scan. IVFFlat applies filters after probing and can otherwise return no
            -- candidate when the nearest merchant is excluded or uncategorised.
            ORDER BY 1 - (embedding <=> :vector::vector) DESC, id ASC
            LIMIT 1
        """.trimIndent()

        val query = databaseClient.sql(sql)
            .bind("vector", vectorString)
            .let { spec ->
                if (excludedMerchantId == null) spec else spec.bind("excludedMerchantId", excludedMerchantId)
            }

        return query
            .map { row, _ ->
                MerchantSimilarityResult(
                    id = row.get("id", UUID::class.java)!!,
                    name = row.get("name", String::class.java)!!,
                    categoryId = requireNotNull(row.get("category_id", UUID::class.java)),
                    similarity = row.get("similarity", java.lang.Double::class.java)?.toDouble() ?: 0.0
                )
            }
            .awaitOneOrNull()
    }
    
    suspend fun updateMerchantEmbedding(merchantId: UUID, embedding: List<Float>) {
        EmbeddingVector.validate(embedding)
        val vectorString = "[${embedding.joinToString(",")}]"
        val sql = "UPDATE merchants SET embedding = :vector::vector WHERE id = :id"
        databaseClient.sql(sql)
            .bind("id", merchantId)
            .bind("vector", vectorString)
            .fetch()
            .rowsUpdated()
            .awaitSingleOrNull()
    }
}

data class MerchantSimilarityResult(
    val id: UUID,
    val name: String,
    val categoryId: UUID,
    val similarity: Double
)
