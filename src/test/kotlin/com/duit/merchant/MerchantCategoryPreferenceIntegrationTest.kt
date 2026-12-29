package com.duit.merchant

import com.duit.privacy.DeletionGuard
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionService
import com.duit.transaction.UpdateTransactionRequest
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=true",
        "app.anomaly.hst.tree-count=3",
        "app.anomaly.hst.max-depth=4",
        "app.anomaly.hst.window-size=4",
        "app.anomaly.hst.size-limit=1",
        "app.anomaly.hst.threshold=0.10",
        "app.anomaly.hst.random-seed=42",
        "app.anomaly.hst.bootstrap-limit=8"
    ]
)
class MerchantCategoryPreferenceIntegrationTest {
    @Autowired
    private lateinit var preferenceRepository: UserMerchantCategoryPreferenceRepository

    @Autowired
    private lateinit var merchantRepository: MerchantRepository

    @Autowired
    private lateinit var similarityRepository: MerchantSimilarityRepository

    @Autowired
    private lateinit var transactionService: TransactionService

    @MockkBean(relaxed = true)
    private lateinit var deletionGuard: DeletionGuard

    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Test
    fun `fresh Flyway schema applies the preference migration after repaired HST V10`() = runBlocking {
        val versions = databaseClient.sql(
            "SELECT version FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank"
        )
            .map { row, _ -> requireNotNull(row.get("version", String::class.java)) }
            .all()
            .collectList()
            .awaitSingle()
        val constraints = databaseClient.sql(
            """
            SELECT conname FROM pg_constraint
            WHERE conrelid = 'user_merchant_category_preferences'::regclass
            ORDER BY conname
            """.trimIndent()
        )
            .map { row, _ -> requireNotNull(row.get("conname", String::class.java)) }
            .all()
            .collectList()
            .awaitSingle()

        assertEquals((1..11).map(Int::toString) + listOf("11.1", "11.2", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30"), versions)
        assertTrue(constraints.any { it.contains("pkey") })
        assertTrue(constraints.any { it.contains("user_id_fkey") })
        assertTrue(constraints.any { it.contains("merchant_id_fkey") })
    }

    @Test
    fun `two users retain independent preferences for the same merchant and owner scoped lookup hides the other users row`() = runBlocking {
        val userA = insertUser()
        val userB = insertUser()
        val food = categoryId("Food & Dining")
        val transport = categoryId("Transport")
        val merchantId = insertMerchant(food)

        preferenceRepository.upsert(userA, merchantId, food, UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT)
        preferenceRepository.upsert(userB, merchantId, transport, UserMerchantCategoryPreferenceSource.EXPLICIT_API)

        assertEquals(food, preferenceRepository.findByUserIdAndMerchantId(userA, merchantId)?.categoryId)
        assertEquals(transport, preferenceRepository.findByUserIdAndMerchantId(userB, merchantId)?.categoryId)
        assertNull(preferenceRepository.findByUserIdAndMerchantId(UUID.randomUUID(), merchantId))
        assertEquals(2L, count("SELECT COUNT(*) FROM user_merchant_category_preferences WHERE merchant_id = :id", merchantId))
    }

    @Test
    fun `user and merchant deletion cascade only their linked preferences`() = runBlocking {
        val userA = insertUser()
        val userB = insertUser()
        val food = categoryId("Food & Dining")
        val merchantId = insertMerchant(food)
        preferenceRepository.upsert(userA, merchantId, food, UserMerchantCategoryPreferenceSource.TRANSACTION_CREATE)
        preferenceRepository.upsert(userB, merchantId, food, UserMerchantCategoryPreferenceSource.TRANSACTION_CREATE)

        execute("DELETE FROM users WHERE id = :id", userA)
        assertNull(preferenceRepository.findByUserIdAndMerchantId(userA, merchantId))
        assertEquals(food, preferenceRepository.findByUserIdAndMerchantId(userB, merchantId)?.categoryId)

        execute("DELETE FROM merchants WHERE id = :id", merchantId)
        assertNull(preferenceRepository.findByUserIdAndMerchantId(userB, merchantId))
    }

    @Test
    fun `database rejects invalid merchant and category references`() = runBlocking {
        val userId = insertUser()
        val food = categoryId("Food & Dining")
        val merchantId = insertMerchant(food)

        assertThrows(RuntimeException::class.java) {
            runBlocking {
                preferenceRepository.upsert(
                    userId,
                    UUID.randomUUID(),
                    food,
                    UserMerchantCategoryPreferenceSource.EXPLICIT_API
                )
            }
        }
        assertThrows(RuntimeException::class.java) {
            runBlocking {
                preferenceRepository.upsert(
                    userId,
                    merchantId,
                    UUID.randomUUID(),
                    UserMerchantCategoryPreferenceSource.EXPLICIT_API
                )
            }
        }
    }

    @Test
    fun `remembered edit keeps the global baseline unchanged and rolls back transaction when preference persistence fails`() = runBlocking {
        val userId = insertUser()
        val food = categoryId("Food & Dining")
        val transport = categoryId("Transport")
        val merchantId = insertMerchant(food)
        val transaction = insertTransaction(userId, merchantId, food)

        val updated = transactionService.updateTransaction(
            userId,
            requireNotNull(transaction.id),
            UpdateTransactionRequest(
                expectedVersion = transaction.version,
                categoryId = transport,
                rememberMerchantCategory = true
            )
        )
        assertEquals(food, merchantCategory(merchantId))
        assertEquals(transport, preferenceRepository.findByUserIdAndMerchantId(userId, merchantId)?.categoryId)

        installFailingPreferenceTrigger()
        try {
            assertThrows(RuntimeException::class.java) {
                runBlocking {
                    transactionService.updateTransaction(
                        userId,
                        requireNotNull(transaction.id),
                        UpdateTransactionRequest(
                            expectedVersion = updated.version,
                            categoryId = food,
                            rememberMerchantCategory = true
                        )
                    )
                }
            }
            assertEquals(transport, transactionCategory(requireNotNull(transaction.id), transaction.occurredAt))
            assertEquals(transport, preferenceRepository.findByUserIdAndMerchantId(userId, merchantId)?.categoryId)
        } finally {
            removeFailingPreferenceTrigger()
        }
    }

    @Test
    fun `concurrent upserts keep one preference row for one user and merchant`() = runBlocking {
        val userId = insertUser()
        val food = categoryId("Food & Dining")
        val transport = categoryId("Transport")
        val merchantId = insertMerchant(food)

        coroutineScope {
            listOf(
                async(Dispatchers.Default) {
                    preferenceRepository.upsert(
                        userId, merchantId, food, UserMerchantCategoryPreferenceSource.TRANSACTION_EDIT
                    )
                },
                async(Dispatchers.Default) {
                    preferenceRepository.upsert(
                        userId, merchantId, transport, UserMerchantCategoryPreferenceSource.EXPLICIT_API
                    )
                }
            ).awaitAll()
        }

        assertEquals(
            1L,
            count(
                """
                SELECT COUNT(*) FROM user_merchant_category_preferences
                WHERE user_id = :userId AND merchant_id = :merchantId
                """.trimIndent(),
                userId,
                merchantId
            )
        )
    }

    @Test
    fun `semantic lookup ignores uncategorised rows and user preferences and supports bound exclusion`() = runBlocking {
        val userId = insertUser()
        val food = categoryId("Food & Dining")
        val transport = categoryId("Transport")
        val queryEmbedding = vector(1.0f, 0.0f)
        val uncategorisedExact = insertSemanticMerchant(null, vector(1.0f, 0.0f))
        val categorisedSecond = insertSemanticMerchant(food, vector(1.0f, 0.01f))
        val categorisedFar = insertSemanticMerchant(transport, vector(0.0f, 1.0f))

        preferenceRepository.upsert(
            userId,
            uncategorisedExact,
            transport,
            UserMerchantCategoryPreferenceSource.EXPLICIT_API
        )

        val nearest = similarityRepository.findNearestCategorisedMerchant(queryEmbedding)
        val excluded = similarityRepository.findNearestCategorisedMerchant(
            queryEmbedding,
            categorisedSecond
        )

        assertEquals(categorisedSecond, nearest?.id)
        assertEquals(food, nearest?.categoryId)
        assertTrue(requireNotNull(nearest).similarity > 0.99)
        assertEquals(categorisedFar, excluded?.id)
        assertEquals(transport, excluded?.categoryId)
        assertEquals(0.0, requireNotNull(excluded).similarity, 1e-12)
    }

    @Test
    fun `new semantic merchant persists a 384 dimensional vector and is retrievable by pgvector`() = runBlocking {
        val label = categoryId("Food & Dining")
        val embedding = List(384) { if (it == 120) 1f else if (it == 0) -0.2f else 0f }
        val example = insertSemanticMerchant(label, embedding)
        val provider = mockk<EmbeddingService>()
        val displayName = "Synthetic Kedai Awan"
        coEvery { provider.getEmbedding(displayName) } returns embedding
        val service = MerchantService(
            merchantRepository,
            MerchantCanonicalizer(),
            GlobalMerchantCategorisationService(provider, similarityRepository),
            provider,
            similarityRepository,
            mockk()
        )

        val created = service.findOrCreate(UUID.randomUUID(), displayName, SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION)
        val candidate = similarityRepository.findNearestCategorisedMerchant(embedding, example)
        assertEquals(label, created.merchant.categoryId)
        assertEquals(created.merchant.id, candidate?.id)
        assertEquals(1.0, requireNotNull(candidate).similarity, 1e-6)
        assertEquals(384L, count("SELECT vector_dims(embedding)::bigint FROM merchants WHERE id = :id", created.merchant.id!!))
    }

    private suspend fun insertUser(): UUID {
        val id = UUID.randomUUID()
        databaseClient.sql(
            """
            INSERT INTO users (id, email, password_hash, full_name)
            VALUES (:id, :email, 'test-hash', 'Merchant preference test')
            """.trimIndent()
        )
            .bind("id", id)
            .bind("email", "$id@example.test")
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        return id
    }

    private suspend fun insertMerchant(categoryId: UUID): UUID {
        val id = UUID.randomUUID()
        databaseClient.sql(
            """
            INSERT INTO merchants (id, name, canonical, category_id)
            VALUES (:id, :name, :canonical, :categoryId)
            """.trimIndent()
        )
            .bind("id", id)
            .bind("name", "Shared Merchant $id")
            .bind("canonical", "sharedmerchant${id.toString().replace("-", "")}")
            .bind("categoryId", categoryId)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        return id
    }

    private suspend fun insertSemanticMerchant(categoryId: UUID?, embedding: List<Float>): UUID {
        val id = UUID.randomUUID()
        val vectorString = "[${embedding.joinToString(",")}]"
        databaseClient.sql(
            """
            INSERT INTO merchants (id, name, canonical, category_id, embedding)
            VALUES (:id, :name, :canonical, :categoryId, :embedding::vector)
            """.trimIndent()
        )
            .bind("id", id)
            .bind("name", "Semantic Merchant $id")
            .bind("canonical", "semanticmerchant${id.toString().replace("-", "")}")
            .let { spec ->
                categoryId?.let { spec.bind("categoryId", it) }
                    ?: spec.bindNull("categoryId", UUID::class.java)
            }
            .bind("embedding", vectorString)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        return id
    }

    private fun vector(first: Float, second: Float): List<Float> =
        listOf(first, second) + List(382) { 0.0f }

    private suspend fun insertTransaction(userId: UUID, merchantId: UUID, categoryId: UUID): Transaction {
        val transaction = Transaction(
            id = UUID.randomUUID(),
            userId = userId,
            amount = BigDecimal("10.0000"),
            currency = "MYR",
            amountMyr = BigDecimal("10.0000"),
            fxRate = BigDecimal.ONE,
            merchantId = merchantId,
            categoryId = categoryId,
            description = null,
            source = "manual",
            occurredAt = Instant.parse("2026-07-01T10:00:00Z")
        )
        databaseClient.sql(
            """
            INSERT INTO transactions (
                id, user_id, amount, currency, amount_myr, fx_rate,
                merchant_id, category_id, description, source, occurred_at, created_at
            ) VALUES (
                :id, :userId, :amount, :currency, :amountMyr, :fxRate,
                :merchantId, :categoryId, :description, :source, :occurredAt, :createdAt
            )
            """.trimIndent()
        )
            .bind("id", transaction.id!!)
            .bind("userId", transaction.userId)
            .bind("amount", transaction.amount)
            .bind("currency", transaction.currency)
            .bind("amountMyr", transaction.amountMyr)
            .bind("fxRate", transaction.fxRate)
            .bind("merchantId", merchantId)
            .bind("categoryId", categoryId)
            .bindNull("description", String::class.java)
            .bind("source", transaction.source)
            .bind("occurredAt", transaction.occurredAt)
            .bind("createdAt", transaction.createdAt)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        return transaction
    }

    private suspend fun categoryId(name: String): UUID = databaseClient.sql(
        "SELECT id FROM categories WHERE name = :name"
    )
        .bind("name", name)
        .map { row, _ -> requireNotNull(row.get("id", UUID::class.java)) }
        .one()
        .awaitSingle()

    private suspend fun merchantCategory(merchantId: UUID): UUID = databaseClient.sql(
        "SELECT category_id FROM merchants WHERE id = :id"
    )
        .bind("id", merchantId)
        .map { row, _ -> requireNotNull(row.get("category_id", UUID::class.java)) }
        .one()
        .awaitSingle()

    private suspend fun transactionCategory(transactionId: UUID, occurredAt: Instant): UUID = databaseClient.sql(
        "SELECT category_id FROM transactions WHERE id = :id AND occurred_at = :occurredAt"
    )
        .bind("id", transactionId)
        .bind("occurredAt", occurredAt)
        .map { row, _ -> requireNotNull(row.get("category_id", UUID::class.java)) }
        .one()
        .awaitSingle()

    private suspend fun count(sql: String, id: UUID): Long = databaseClient.sql(sql)
        .bind("id", id)
        .map { row, _ -> requireNotNull(row.get(0, java.lang.Long::class.java)).toLong() }
        .one()
        .awaitSingle()

    private suspend fun count(sql: String, userId: UUID, merchantId: UUID): Long = databaseClient.sql(sql)
        .bind("userId", userId)
        .bind("merchantId", merchantId)
        .map { row, _ -> requireNotNull(row.get(0, java.lang.Long::class.java)).toLong() }
        .one()
        .awaitSingle()

    private suspend fun execute(sql: String, id: UUID) {
        databaseClient.sql(sql).bind("id", id).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun installFailingPreferenceTrigger() {
        databaseClient.sql(
            """
            CREATE OR REPLACE FUNCTION fail_merchant_preference_insert()
            RETURNS trigger LANGUAGE plpgsql
            AS 'BEGIN RAISE EXCEPTION ''forced merchant preference persistence failure''; END'
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            CREATE TRIGGER fail_merchant_preference_insert_trigger
            BEFORE INSERT OR UPDATE ON user_merchant_category_preferences
            FOR EACH ROW EXECUTE FUNCTION fail_merchant_preference_insert()
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun removeFailingPreferenceTrigger() {
        databaseClient.sql(
            "DROP TRIGGER IF EXISTS fail_merchant_preference_insert_trigger ON user_merchant_category_preferences"
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            "DROP FUNCTION IF EXISTS fail_merchant_preference_insert()"
        ).fetch().rowsUpdated().awaitSingle()
    }

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_merchant_preference_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/" + postgres.databaseName
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
