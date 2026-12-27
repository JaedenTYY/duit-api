package com.duit.anomaly

import com.duit.transaction.Transaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
import java.sql.SQLException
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
class AnomalyPersistenceIntegrationTest {
    @Autowired
    private lateinit var service: AnomalyDetectionService

    @Autowired
    private lateinit var modelRepository: AnomalyModelRepository

    @Autowired
    private lateinit var resultRepository: AnomalyProcessingResultRepository

    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Test
    fun `fresh database applies the real Flyway chain including processing results`() = runBlocking {
        val migrations = databaseClient.sql(
            """
            SELECT version, success
            FROM flyway_schema_history
            WHERE version IS NOT NULL
            ORDER BY installed_rank
            """.trimIndent()
        )
            .map { row, _ ->
                requireNotNull(row.get("version", String::class.java)) to
                    requireNotNull(
                        row.get("success", java.lang.Boolean::class.java)
                    ).booleanValue()
            }
            .all()
            .collectList()
            .awaitSingle()
        val columns = databaseClient.sql(
            """
            SELECT column_name
            FROM information_schema.columns
            WHERE table_schema = 'public'
              AND table_name = 'anomaly_transaction_scores'
            """.trimIndent()
        )
            .map { row, _ -> requireNotNull(row.get("column_name", String::class.java)) }
            .all()
            .collectList()
            .awaitSingle()
        val constraints = databaseClient.sql(
            """
            SELECT conname
            FROM pg_constraint
            WHERE conname IN (
                'uq_transactions_id_occurred_at_user',
                'fk_anomaly_transaction_scores_transaction_owner'
            )
            ORDER BY conname
            """.trimIndent()
        )
            .map { row, _ -> requireNotNull(row.get("conname", String::class.java)) }
            .all()
            .collectList()
            .awaitSingle()

        assertEquals((1..11).map(Int::toString) + listOf("11.1", "11.2", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30"), migrations.map { it.first })
        assertTrue(migrations.all { it.second })
        assertTrue(
            columns.containsAll(
                listOf(
                    "transaction_id",
                    "transaction_occurred_at",
                    "user_id",
                    "model_version",
                    "anomaly_score",
                    "cold_start",
                    "alert_id"
                )
            )
        )
        assertEquals(
            listOf(
                "fk_anomaly_transaction_scores_transaction_owner",
                "uq_transactions_id_occurred_at_user"
            ),
            constraints
        )
    }

    @Test
    fun `real repositories round trip versioned JSONB and enforce result ownership`() = runBlocking {
        val ownerId = insertUser()
        val otherUserId = insertUser()
        val transaction = transaction(ownerId, "20.0000", "2026-07-01T04:00:00Z")
        insertTransaction(transaction)

        val first = service.processTransaction(transaction)
        val restored = modelRepository.initializeAndLock(ownerId).awaitSingle()
        val ownedResult = resultRepository.findByTransactionIdAndUserId(
            transaction.id!!,
            ownerId
        ).awaitSingle()
        val crossUserResult = resultRepository.findByTransactionIdAndUserId(
            transaction.id!!,
            otherUserId
        ).awaitSingleOrNull()

        assertTrue(first.scoring.coldStart)
        assertEquals(HstAnomalyScorer.MODEL_VERSION, restored.modelVersion)
        assertNotNull(restored.hst!!.identity)
        assertEquals(first.scoring, ownedResult.scoring)
        assertEquals(transaction.occurredAt, ownedResult.transactionOccurredAt)
        assertNull(crossUserResult)
    }

    @Test
    fun `score insert rejects a user who does not own the transaction`() = runBlocking {
        val ownerId = insertUser()
        val wrongUserId = insertUser()
        val transaction = transaction(ownerId, "20.0000", "2026-07-11T04:00:00.123456Z")
        insertTransaction(transaction)

        assertThrows(RuntimeException::class.java) {
            runBlocking {
                resultRepository.save(
                    transaction.id!!,
                    transaction.occurredAt,
                    wrongUserId,
                    scoringResult(),
                    null
                ).awaitSingleOrNull()
            }
        }
        assertEquals(
            0,
            count(
                "SELECT COUNT(*) FROM anomaly_transaction_scores WHERE transaction_id = :id",
                transaction.id!!
            )
        )
    }

    @Test
    fun `score insert rejects a nonexistent transaction`() = runBlocking {
        val userId = insertUser()
        val missingTransactionId = UUID.randomUUID()

        assertThrows(RuntimeException::class.java) {
            runBlocking {
                resultRepository.save(
                    missingTransactionId,
                    Instant.parse("2026-07-12T04:00:00Z"),
                    userId,
                    scoringResult(),
                    null
                ).awaitSingleOrNull()
            }
        }
        assertEquals(
            0,
            count(
                "SELECT COUNT(*) FROM anomaly_transaction_scores WHERE transaction_id = :id",
                missingTransactionId
            )
        )
    }

    @Test
    fun `deleting a transaction cascades to its processing result`() = runBlocking {
        val userId = insertUser()
        val transaction = transaction(userId, "20.0000", "2026-07-13T04:00:00.654321Z")
        insertTransaction(transaction)
        service.processTransaction(transaction)

        val deleted = databaseClient.sql(
            """
            DELETE FROM transactions
            WHERE id = :id AND occurred_at = :occurredAt
            """.trimIndent()
        )
            .bind("id", transaction.id!!)
            .bind("occurredAt", transaction.occurredAt)
            .fetch()
            .rowsUpdated()
            .awaitSingle()

        assertEquals(1L, deleted)
        assertEquals(
            0,
            count(
                "SELECT COUNT(*) FROM anomaly_transaction_scores WHERE transaction_id = :id",
                transaction.id!!
            )
        )
    }

    @Test
    fun `FOR UPDATE lock prevents a concurrent writer from taking the model row`() {
        val userId = runBlocking { insertUser() }
        postgres.createConnection("").use { setup ->
            setup.prepareStatement(
                "INSERT INTO anomaly_models (user_id, state) VALUES (?, '{}'::jsonb)"
            ).use {
                it.setObject(1, userId)
                it.executeUpdate()
            }
        }

        postgres.createConnection("").use { first ->
            postgres.createConnection("").use { second ->
                first.autoCommit = false
                second.autoCommit = false
                first.prepareStatement(
                    "SELECT state FROM anomaly_models WHERE user_id = ? FOR UPDATE"
                ).use {
                    it.setObject(1, userId)
                    it.executeQuery().use { result -> result.next() }
                }
                second.createStatement().use { it.execute("SET LOCAL lock_timeout = '250ms'") }

                assertThrows(SQLException::class.java) {
                    second.prepareStatement(
                        "SELECT state FROM anomaly_models WHERE user_id = ? FOR UPDATE"
                    ).use {
                        it.setObject(1, userId)
                        it.executeQuery()
                    }
                }
                first.rollback()
                second.rollback()
            }
        }
    }

    @Test
    fun `concurrent duplicate uses one model update and one persisted result`() = runBlocking {
        val userId = insertUser()
        insertNormalHistory(userId)
        val transaction = transaction(userId, "9999.0000", "2026-07-09T19:00:00Z")
        insertTransaction(transaction)

        val results = coroutineScope {
            listOf(
                async(Dispatchers.Default) { service.processTransaction(transaction) },
                async(Dispatchers.Default) { service.processTransaction(transaction) }
            ).awaitAll()
        }
        val model = modelRepository.initializeAndLock(userId).awaitSingle()
        val scoreCount = count(
            "SELECT COUNT(*) FROM anomaly_transaction_scores WHERE transaction_id = :id",
            transaction.id!!
        )
        val alertCount = count(
            "SELECT COUNT(*) FROM anomaly_alerts WHERE transaction_id = :id",
            transaction.id!!
        )

        assertEquals(results[0].scoring, results[1].scoring)
        assertNotNull(results[0].alert)
        assertEquals(results[0].alert!!.id, results[1].alert!!.id)
        assertEquals(5, model.observationCount)
        assertEquals(5, model.hst!!.samplesSeen)
        assertEquals(1, scoreCount)
        assertEquals(1, alertCount)
    }

    @Test
    fun `result persistence failure rolls back model and alert atomically`() = runBlocking {
        val userId = insertUser()
        insertNormalHistory(userId)
        val transaction = transaction(userId, "9999.0000", "2026-07-10T19:00:00Z")
        insertTransaction(transaction)
        installFailingResultTrigger()

        try {
            assertThrows(RuntimeException::class.java) {
                runBlocking { service.processTransaction(transaction) }
            }

            assertEquals(0, count("SELECT COUNT(*) FROM anomaly_models WHERE user_id = :id", userId))
            assertEquals(
                0,
                count(
                    "SELECT COUNT(*) FROM anomaly_alerts WHERE transaction_id = :id",
                    transaction.id!!
                )
            )
            assertEquals(
                0,
                count(
                    "SELECT COUNT(*) FROM anomaly_transaction_scores WHERE transaction_id = :id",
                    transaction.id!!
                )
            )
        } finally {
            removeFailingResultTrigger()
        }
    }

    private suspend fun insertNormalHistory(userId: UUID) {
        repeat(4) { index ->
            insertTransaction(
                transaction(
                    userId,
                    "20.0000",
                    "2026-07-0${index + 1}T04:00:00Z"
                )
            )
        }
    }

    private suspend fun insertUser(): UUID {
        val userId = UUID.randomUUID()
        databaseClient.sql(
            """
            INSERT INTO users (id, email, password_hash, full_name)
            VALUES (:id, :email, 'test-hash', 'HST integration user')
            """.trimIndent()
        )
            .bind("id", userId)
            .bind("email", "$userId@example.test")
            .fetch()
            .rowsUpdated()
            .awaitSingle()
        return userId
    }

    private suspend fun insertTransaction(transaction: Transaction) {
        databaseClient.sql(
            """
            INSERT INTO transactions (
                id, user_id, amount, currency, amount_myr, fx_rate,
                merchant_id, category_id, description, source, occurred_at, created_at
            )
            VALUES (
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
            .bindNull("merchantId", UUID::class.java)
            .bindNull("categoryId", UUID::class.java)
            .bindNull("description", String::class.java)
            .bind("source", transaction.source)
            .bind("occurredAt", transaction.occurredAt)
            .bind("createdAt", transaction.createdAt)
            .fetch()
            .rowsUpdated()
            .awaitSingle()
    }

    private suspend fun count(sql: String, id: UUID): Long =
        databaseClient.sql(sql)
            .bind("id", id)
            .map { row, _ -> requireNotNull(row.get(0, java.lang.Long::class.java)).toLong() }
            .one()
            .awaitSingle()

    private suspend fun installFailingResultTrigger() {
        databaseClient.sql(
            """
            CREATE OR REPLACE FUNCTION fail_anomaly_result_insert()
            RETURNS trigger
            LANGUAGE plpgsql
            AS 'BEGIN RAISE EXCEPTION ''forced anomaly result persistence failure''; END'
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            CREATE TRIGGER fail_anomaly_result_insert_trigger
            BEFORE INSERT ON anomaly_transaction_scores
            FOR EACH ROW EXECUTE FUNCTION fail_anomaly_result_insert()
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun removeFailingResultTrigger() {
        databaseClient.sql(
            "DROP TRIGGER IF EXISTS fail_anomaly_result_insert_trigger ON anomaly_transaction_scores"
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            "DROP FUNCTION IF EXISTS fail_anomaly_result_insert()"
        ).fetch().rowsUpdated().awaitSingle()
    }

    private fun scoringResult() = AnomalyScoringResult(
        score = BigDecimal("0.250000"),
        threshold = BigDecimal("0.950000"),
        rawHstMassDepthScore = 10.0,
        title = "Integration fixture",
        explanation = "Database relationship fixture",
        features = AnomalyFeatureVector(),
        isAnomaly = false,
        coldStart = false
    )

    private fun transaction(
        userId: UUID,
        amount: String,
        occurredAt: String
    ) = Transaction(
        id = UUID.randomUUID(),
        userId = userId,
        amount = amount.toBigDecimal(),
        currency = "MYR",
        amountMyr = amount.toBigDecimal(),
        fxRate = BigDecimal.ONE,
        merchantId = null,
        categoryId = null,
        description = null,
        source = "manual",
        occurredAt = Instant.parse(occurredAt),
        createdAt = Instant.parse(occurredAt).plusSeconds(1)
    )

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_hst_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/" +
                    postgres.databaseName
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
