package com.duit.transaction

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.ReportingPeriodPolicy
import com.duit.insight.InsightNotFoundException
import com.duit.insight.InsightRepository
import com.duit.insight.InsightWeekCategory
import com.duit.insight.WeeklyInsightContent
import com.duit.insight.WeeklyInsightGeneratorService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import java.time.LocalDate
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class TransactionSummaryDatabaseIntegrationTest {
    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Autowired
    private lateinit var repository: TransactionSummaryRepository

    @Autowired
    private lateinit var insights: InsightRepository

    @Autowired
    private lateinit var weeklyInsights: WeeklyInsightGeneratorService

    @BeforeEach
    fun seed() = runBlocking {
        databaseClient.sql("TRUNCATE users, categories CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `numeric amount and fx maximums round trip exactly`() = runBlocking {
        val transactionId = UUID.fromString("30000000-0000-0000-0000-000000000004")
        databaseClient.sql(
            """
            INSERT INTO transactions(
              id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at
            ) VALUES (
              :id,:userId,:amount,'MYR',:amountMyr,:rate,'manual','2026-07-15T00:00:00Z'
            )
            """.trimIndent()
        )
            .bind("id", transactionId)
            .bind("userId", USER_ID)
            .bind("amount", BigDecimal("99999999.9999"))
            .bind("amountMyr", BigDecimal("99999999.9999"))
            .bind("rate", BigDecimal("9999.999999"))
            .fetch()
            .rowsUpdated()
            .awaitSingle()

        val values = databaseClient.sql(
            "SELECT amount, amount_myr, fx_rate FROM transactions WHERE id = :id"
        )
            .bind("id", transactionId)
            .map { row, _ ->
                Triple(
                    requireNotNull(row.get("amount", BigDecimal::class.java)),
                    requireNotNull(row.get("amount_myr", BigDecimal::class.java)),
                    requireNotNull(row.get("fx_rate", BigDecimal::class.java))
                )
            }
            .one()
            .awaitSingle()

        assertThat(values.first).isEqualByComparingTo("99999999.9999")
        assertThat(values.second).isEqualByComparingTo("99999999.9999")
        assertThat(values.third).isEqualByComparingTo("9999.999999")
        Unit
    }

    @Test
    fun `service boundary accepts representable conversion and rejects overflow before SQL`() = runBlocking {
        val safe = FinancialDecimalPolicy.conversion("49999999.9999", "SGD", "2.000000")
        val transactionId = UUID.fromString("30000000-0000-0000-0000-000000000005")
        databaseClient.sql(
            """
            INSERT INTO transactions(
              id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at
            ) VALUES (
              :id,:userId,:amount,:currency,:amountMyr,:rate,'manual','2026-07-15T00:00:00Z'
            )
            """.trimIndent()
        )
            .bind("id", transactionId)
            .bind("userId", USER_ID)
            .bind("amount", safe.amount)
            .bind("currency", safe.currency.name)
            .bind("amountMyr", safe.amountMyr)
            .bind("rate", safe.fxRate)
            .fetch()
            .rowsUpdated()
            .awaitSingle()

        val storedAmountMyr = databaseClient.sql(
            "SELECT amount_myr FROM transactions WHERE id = :id"
        )
            .bind("id", transactionId)
            .map { row, _ -> requireNotNull(row.get("amount_myr", BigDecimal::class.java)) }
            .one()
            .awaitSingle()
        assertThat(storedAmountMyr).isEqualByComparingTo("99999999.9998")

        val countBeforeRejectedInput = transactionCount()
        val error = assertThrows<FinancialValidationException> {
            FinancialDecimalPolicy.conversion("50000000.0000", "SGD", "2.000000")
        }
        assertThat(error.field).isEqualTo("amountMyr")
        assertThat(transactionCount()).isEqualTo(countBeforeRejectedInput)
        Unit
    }

    @Test
    fun `monthly SQL aggregation uses Malaysian half-open boundaries and deterministic ties`() = runBlocking {
        val period = ReportingPeriodPolicy().month(2026, 7)
        val total = repository.total(USER_ID, period.from, period.to).awaitSingle()
        val categories = repository.categoryTotals(USER_ID, period.from, period.to).collectList().awaitSingle()

        assertThat(total.total).isEqualByComparingTo("20.0000")
        assertThat(total.transactionCount).isEqualTo(2)
        assertThat(categories.map { it.categoryName }).containsExactly("Alpha", "Beta")
        assertThat(categories.map { it.total }).allSatisfy { amount ->
            assertThat(amount).isEqualByComparingTo("10.0000")
        }
        Unit
    }

    @Test
    fun `a review opens the expenses of its own week, and only for its owner`() = runBlocking {
        val lastWeekOfJuly = saveReview("2026-07-31")
        val week = weeklyInsights.week(USER_ID, lastWeekOfJuly).awaitSingle()
        assertThat(week.expenses.map { it.id.toString().takeLast(1) to it.categoryName }).containsExactly("2" to "Beta")
        assertThat(week.expenses.single().amount).isEqualTo("10.0000")
        assertThat(week.expenses.single().name).isEqualTo("Unknown merchant")
        assertThat(week.previousCategories).isEmpty()

        val secondWeekOfJuly = weeklyInsights.week(USER_ID, saveReview("2026-07-14")).awaitSingle()
        assertThat(secondWeekOfJuly.expenses).isEmpty()
        assertThat(secondWeekOfJuly.previousCategories).containsExactly(InsightWeekCategory("Alpha", "10.0000"))

        assertThrows<InsightNotFoundException> { weeklyInsights.week(UUID.randomUUID(), lastWeekOfJuly).awaitSingle() }
        Unit
    }

    private suspend fun saveReview(periodEnd: String): UUID {
        val end = LocalDate.parse(periodEnd)
        val content = WeeklyInsightContent(
            headline = "Headline", summary = "Summary", findings = emptyList(), recommendation = "Tip", positiveNote = "Note"
        )
        return insights.save(USER_ID, end.minusDays(6), end, content).awaitSingle().id
    }

    private suspend fun transactionCount(): Long = databaseClient.sql("SELECT COUNT(*) AS count FROM transactions")
        .map { row, _ -> requireNotNull(row.get("count", java.lang.Long::class.java)).toLong() }
        .one()
        .awaitSingle()

    companion object {
        private val USER_ID = UUID.fromString("10000000-0000-0000-0000-000000000001")

        private const val SEED_SQL = """
            INSERT INTO users(id,email,password_hash,full_name)
            VALUES ('10000000-0000-0000-0000-000000000001','financial@test.invalid','hash','Financial Test');
            INSERT INTO categories(id,name,icon,color) VALUES
              ('20000000-0000-0000-0000-000000000001','Alpha',NULL,NULL),
              ('20000000-0000-0000-0000-000000000002','Beta',NULL,NULL);
            INSERT INTO transactions(
              id,user_id,amount,currency,amount_myr,fx_rate,category_id,source,occurred_at
            ) VALUES
              ('30000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001',10.0000,'MYR',10.0000,1.000000,'20000000-0000-0000-0000-000000000001','manual','2026-06-30T16:00:00Z'),
              ('30000000-0000-0000-0000-000000000002','10000000-0000-0000-0000-000000000001',10.0000,'MYR',10.0000,1.000000,'20000000-0000-0000-0000-000000000002','manual','2026-07-31T15:59:59Z'),
              ('30000000-0000-0000-0000-000000000003','10000000-0000-0000-0000-000000000001',99.0000,'MYR',99.0000,1.000000,'20000000-0000-0000-0000-000000000001','manual','2026-07-31T16:00:00Z');
        """

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_financial_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/${postgres.databaseName}"
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
