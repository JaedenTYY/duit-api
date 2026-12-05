package com.duit.profile

import com.duit.privacy.DeletionGuard
import com.ninjasquad.springmockk.MockkBean
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class FinancialHabitsIntegrationTest {
    @Autowired
    private lateinit var repository: FinancialHabitsRepository

    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @MockkBean(relaxed = true)
    private lateinit var deletionGuard: DeletionGuard

    private val answers = SaveFinancialHabitsRequest(
        PaymentMethod.EWALLET, IncomeCycle.MONTHLY, SpendArea.FOOD, SplitFrequency.WEEKLY, FinancialGoal.SAVE
    )

    @Test
    fun `returns null before onboarding, then upserts in place and stays owner scoped`() = runBlocking {
        val userA = insertUser()
        val userB = insertUser()
        assertNull(repository.findByUserId(userA).awaitSingleOrNull())

        val first = repository.upsert(userA, answers).awaitSingle()
        val second = repository.upsert(userA, answers.copy(primaryGoal = FinancialGoal.CATCH_UNUSUAL)).awaitSingle()

        assertEquals(FinancialGoal.CATCH_UNUSUAL, repository.findByUserId(userA).awaitSingleOrNull()?.primaryGoal)
        assertEquals(first.createdAt, second.createdAt)
        assertNull(repository.findByUserId(userB).awaitSingleOrNull())
        assertEquals(1L, countFor(userA))
    }

    @Test
    fun `skipping records completion and replay does not change timestamps`() = runBlocking {
        val userId = insertUser()
        val first = repository.upsert(userId, SaveFinancialHabitsRequest()).awaitSingle()
        assertNull(first.primaryGoal)
        assertEquals(first, repository.upsert(userId, SaveFinancialHabitsRequest()).awaitSingle())
        assertEquals(first, repository.findByUserId(userId).awaitSingle())
        assertEquals(1L, countFor(userId))
    }

    @Test
    fun `deleting the user cascades their habits`() = runBlocking {
        val userId = insertUser()
        repository.upsert(userId, answers).awaitSingle()

        databaseClient.sql("DELETE FROM users WHERE id = :id").bind("id", userId).fetch().rowsUpdated().awaitSingle()

        assertEquals(0L, countFor(userId))
    }

    @Test
    fun `database rejects values outside the known answer set`() {
        val userId = runBlocking { insertUser() }
        assertThrows(RuntimeException::class.java) {
            runBlocking {
                databaseClient.sql(
                    """
                    INSERT INTO user_financial_habits
                        (user_id, payment_method, income_cycle, top_spend_area, split_frequency, primary_goal)
                    VALUES (:id, 'CRYPTO', 'MONTHLY', 'FOOD', 'WEEKLY', 'SAVE')
                    """.trimIndent()
                ).bind("id", userId).fetch().rowsUpdated().awaitSingle()
            }
        }
    }

    private suspend fun insertUser(): UUID {
        val id = UUID.randomUUID()
        databaseClient.sql(
            "INSERT INTO users (id, email, password_hash, full_name) VALUES (:id, :email, 'test-hash', 'Habits test')"
        ).bind("id", id).bind("email", "$id@example.test").fetch().rowsUpdated().awaitSingle()
        return id
    }

    private suspend fun countFor(userId: UUID): Long = databaseClient.sql(
        "SELECT COUNT(*) AS n FROM user_financial_habits WHERE user_id = :id"
    ).bind("id", userId).map { row, _ -> requireNotNull(row.get("n", java.lang.Long::class.java)).toLong() }.one().awaitSingle()

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4").asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_financial_habits_test")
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
