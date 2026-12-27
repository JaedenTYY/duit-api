package com.duit.transaction

import com.duit.insight.TransactionInsightAggregationRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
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
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class PersonalShareSpendingIntegrationTest {
    @Autowired private lateinit var databaseClient: DatabaseClient
    @Autowired private lateinit var summaries: TransactionSummaryRepository
    @Autowired private lateinit var transactions: TransactionService
    @Autowired private lateinit var insights: TransactionInsightAggregationRepository

    @BeforeEach
    fun seed() = runBlocking {
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `spending counts only your share of bills friends share, while paid out is the whole bill only when you paid it`() = runBlocking {
        val total = summaries.total(USER, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"))
            .awaitSingle()

        // 50 (guests owe 30+20 of 100) + 50 (you paid 90; Alex owes 40, 20 unclaimed stays yours)
        // + 25 (Alex paid; you claimed 25) + 10 (not split) + 28.2 (USD bill: 6 of 10 is yours, on RM 47)
        // + 15 (Mei paid; you claimed 15 of 40).
        assertThat(total.total).isEqualByComparingTo(BigDecimal("178.2000"))
        // The whole of 100 + 90 + 10 + 47, and only your 25 and 15 of what Alex and Mei paid.
        assertThat(total.paidOut).isEqualByComparingTo(BigDecimal("287.0000"))
        assertThat(total.transactionCount).isEqualTo(6)

        val byCategory = summaries.categoryTotals(USER, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"))
            .collectList().awaitSingle()
        assertThat(byCategory.sumOf { it.total }).isEqualByComparingTo(BigDecimal("178.2000"))
        Unit
    }

    @Test
    fun `each expense shows your own part in its own currency`() = runBlocking {
        val page = transactions.getTransactions(USER, 20, null, null).transactions
        assertThat(page.associate { it.description to it.personalAmount }).isEqualTo(
            mapOf(
                "Dinner" to "50.0000", "Trip lunch" to "50.0000", "Trip taxi" to "25.0000", "Coffee" to "10.0000",
                "Online" to "6.0000", "Supper" to "15.0000"
            )
        )
        Unit
    }

    @Test
    fun `only friends who owe you count as owing, not yourself or people on a bill someone else paid`() = runBlocking {
        val owed = insights.billSettlementAggregate(USER, Instant.now().minusSeconds(3600), Instant.now().plusSeconds(3600)).awaitSingle()
        assertThat(owed.billsCreated).isEqualTo(5)
        // Mei and Arjun for dinner, Alex for the lunch, Sam for the online order.
        assertThat(owed.participants).isEqualTo(4)
        Unit
    }

    companion object {
        private val USER = UUID.fromString("11000000-0000-0000-0000-000000000001")

        private const val SEED_SQL = """
            INSERT INTO users(id,email,password_hash,full_name) VALUES
              ('11000000-0000-0000-0000-000000000001','share@test.invalid','hash','Share Tester');
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,description,source,occurred_at) VALUES
              ('31000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001',100,'MYR',100,1,'Dinner','manual','2026-12-02T12:00:00Z'),
              ('31000000-0000-0000-0000-000000000002','11000000-0000-0000-0000-000000000001',90,'MYR',90,1,'Trip lunch','manual','2026-12-03T12:00:00Z'),
              ('31000000-0000-0000-0000-000000000003','11000000-0000-0000-0000-000000000001',60,'MYR',60,1,'Trip taxi','manual','2026-12-04T12:00:00Z'),
              ('31000000-0000-0000-0000-000000000004','11000000-0000-0000-0000-000000000001',10,'MYR',10,1,'Coffee','manual','2026-12-05T12:00:00Z'),
              ('31000000-0000-0000-0000-000000000005','11000000-0000-0000-0000-000000000001',10,'USD',47,4.7,'Online','manual','2026-12-06T12:00:00Z'),
              ('31000000-0000-0000-0000-000000000006','11000000-0000-0000-0000-000000000001',40,'MYR',40,1,'Supper','manual','2026-12-07T12:00:00Z');
            INSERT INTO split_groups(id,owner_user_id,name,share_token) VALUES
              ('41000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001','Trip','share-group-token');
            INSERT INTO split_group_members(id,group_id,display_name,member_token,linked_user_id) VALUES
              ('42000000-0000-0000-0000-000000000001','41000000-0000-0000-0000-000000000001','You','member-own','11000000-0000-0000-0000-000000000001'),
              ('42000000-0000-0000-0000-000000000002','41000000-0000-0000-0000-000000000001','Alex','member-alex',NULL);
            INSERT INTO bills(id,owner_user_id,share_token,currency,subtotal,total_amount,expires_at,
                              source_transaction_id,source_transaction_occurred_at,group_id,paid_by_member_id) VALUES
              ('51000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001','bill-1','MYR',100,100,'2027-01-01T00:00:00Z',
               '31000000-0000-0000-0000-000000000001','2026-12-02T12:00:00Z',NULL,NULL),
              ('51000000-0000-0000-0000-000000000002','11000000-0000-0000-0000-000000000001','bill-2','MYR',90,90,'2027-01-01T00:00:00Z',
               '31000000-0000-0000-0000-000000000002','2026-12-03T12:00:00Z','41000000-0000-0000-0000-000000000001','42000000-0000-0000-0000-000000000001'),
              ('51000000-0000-0000-0000-000000000003','11000000-0000-0000-0000-000000000001','bill-3','MYR',60,60,'2027-01-01T00:00:00Z',
               '31000000-0000-0000-0000-000000000003','2026-12-04T12:00:00Z','41000000-0000-0000-0000-000000000001','42000000-0000-0000-0000-000000000002'),
              ('51000000-0000-0000-0000-000000000005','11000000-0000-0000-0000-000000000001','bill-5','USD',10,10,'2027-01-01T00:00:00Z',
               '31000000-0000-0000-0000-000000000005','2026-12-06T12:00:00Z',NULL,NULL),
              ('51000000-0000-0000-0000-000000000006','11000000-0000-0000-0000-000000000001','bill-6','MYR',40,40,'2027-01-01T00:00:00Z',
               '31000000-0000-0000-0000-000000000006','2026-12-07T12:00:00Z',NULL,NULL);
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed,group_member_id,linked_user_id) VALUES
              ('51000000-0000-0000-0000-000000000001','Mei','p-1a',30,NULL,NULL),
              ('51000000-0000-0000-0000-000000000001','Arjun','p-1b',20,NULL,NULL),
              ('51000000-0000-0000-0000-000000000002','You','p-2a',30,'42000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001'),
              ('51000000-0000-0000-0000-000000000002','Alex','p-2b',40,'42000000-0000-0000-0000-000000000002',NULL),
              ('51000000-0000-0000-0000-000000000003','You','p-3a',25,'42000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001'),
              ('51000000-0000-0000-0000-000000000003','Alex','p-3b',35,'42000000-0000-0000-0000-000000000002',NULL),
              ('51000000-0000-0000-0000-000000000005','Sam','p-5a',4,NULL,NULL),
              ('51000000-0000-0000-0000-000000000006','You','p-6a',15,NULL,'11000000-0000-0000-0000-000000000001'),
              ('51000000-0000-0000-0000-000000000006','Mei','p-6b',20,NULL,NULL);
            UPDATE bills SET paid_by_participant_id=(SELECT id FROM bill_participants WHERE participant_token='p-6b')
            WHERE id='51000000-0000-0000-0000-000000000006';
        """

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_personal_share_test")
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
