package com.duit.anomaly

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.r2dbc.spi.ConnectionFactories
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.r2dbc.core.DatabaseClient
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.test.StepVerifier
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Duration
import java.util.UUID

@Testcontainers(disabledWithoutDocker = true)
class AnomalyPersistenceIntegrationTest {
    private val objectMapper = jacksonObjectMapper().findAndRegisterModules()
    private val databaseClient by lazy {
        DatabaseClient.create(
            ConnectionFactories.get(
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/" +
                    "${postgres.databaseName}?user=${postgres.username}&password=${postgres.password}"
            )
        )
    }

    @BeforeEach
    fun resetSchema() {
        postgres.createConnection("").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE IF EXISTS anomaly_alerts")
                statement.execute("DROP TABLE IF EXISTS anomaly_models")
                statement.execute(
                    """
                    CREATE TABLE anomaly_models (
                        user_id UUID PRIMARY KEY,
                        state JSONB NOT NULL,
                        updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                    )
                    """.trimIndent()
                )
                statement.execute(
                    """
                    CREATE TABLE anomaly_alerts (
                        id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                        user_id UUID NOT NULL,
                        transaction_id UUID NOT NULL UNIQUE,
                        anomaly_score NUMERIC(8,6) NOT NULL,
                        threshold NUMERIC(8,6) NOT NULL,
                        features JSONB NOT NULL,
                        title VARCHAR(160) NOT NULL,
                        explanation TEXT NOT NULL,
                        status VARCHAR(20) NOT NULL DEFAULT 'pending',
                        created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                    )
                    """.trimIndent()
                )
            }
        }
    }

    @Test
    fun `JSONB state round trip preserves sparse HST state`() {
        val repository = AnomalyModelRepository(databaseClient, objectMapper)
        val userId = UUID.randomUUID()
        val algorithm = StreamingHalfSpaceTrees(configuration())
        var state = algorithm.initialState()
        repeat(configuration().windowSize) {
            state = algorithm.observe(state, vector(0.2)).state
        }
        val expected = OnlineAnomalyModel(
            algorithm = HstAnomalyScorer.ALGORITHM,
            modelVersion = HstAnomalyScorer.MODEL_VERSION,
            hst = state,
            observationCount = configuration().windowSize.toLong()
        )

        StepVerifier.create(
            repository.initializeAndLock(userId)
                .then(repository.save(userId, expected))
                .then(repository.initializeAndLock(userId))
        )
            .assertNext { actual -> assertEquals(expected, actual) }
            .verifyComplete()
    }

    @Test
    fun `legacy JSONB is readable and remains marked incompatible`() {
        val userId = UUID.randomUUID()
        StepVerifier.create(
            databaseClient.sql(
                """
                INSERT INTO anomaly_models (user_id, state)
                VALUES (:userId, CAST(:state AS JSONB))
                """.trimIndent()
            )
                .bind("userId", userId)
                .bind("state", """{"observationCount":12,"merchantCounts":{"legacy":3}}""")
                .fetch()
                .rowsUpdated()
                .then(AnomalyModelRepository(databaseClient, objectMapper).initializeAndLock(userId))
        )
            .assertNext { model ->
                assertEquals(12, model.observationCount)
                assertFalse(HstAnomalyScorer(properties()).isCompatible(model))
            }
            .verifyComplete()
    }

    @Test
    fun `FOR UPDATE lock prevents a concurrent writer from taking the same model row`() {
        val userId = UUID.randomUUID()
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
    fun `alert transaction uniqueness returns original alert on duplicate save`() {
        val repository = AnomalyAlertRepository(databaseClient, objectMapper)
        val userId = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        val result = AnomalyScoringResult(
            score = BigDecimal("0.990000"),
            threshold = BigDecimal("0.980000"),
            rawHstMassDepthScore = 5.0,
            title = "Unusual transaction",
            explanation = "Synthetic integration fixture",
            features = AnomalyFeatureVector(),
            isAnomaly = true,
            coldStart = false
        )

        StepVerifier.create(
            repository.save(userId, transactionId, result)
                .flatMap { first ->
                    repository.save(userId, transactionId, result).map { second -> first to second }
                }
                .timeout(Duration.ofSeconds(5))
        )
            .assertNext { (first, second) -> assertEquals(first.id, second.id) }
            .verifyComplete()
    }

    private fun properties() = AnomalyProperties(
        hst = HstProperties(
            treeCount = 3,
            maxDepth = 4,
            windowSize = 4,
            sizeLimit = 1,
            bootstrapLimit = 4
        )
    )

    private fun configuration() =
        properties().hst.algorithmConfiguration(HstFeatureProjector.FEATURE_NAMES.size)

    private fun vector(value: Double) =
        HstFeatureVector(List(HstFeatureProjector.FEATURE_NAMES.size) { value })

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_hst_test")
            withUsername("duit")
            withPassword("duit_test")
        }
    }
}
