package com.duit.gmail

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
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class GmailPossibleDuplicateIntegrationTest {
    @Autowired private lateinit var databaseClient: DatabaseClient
    @Autowired private lateinit var extractions: GmailExtractionService

    @BeforeEach
    fun seed() = runBlocking {
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `a pending email receipt points at the closest expense with the same amount`() = runBlocking {
        val pending = extractions.list(USER, EmailExtractionStatus.pending).collectList().awaitSingle()
            .associateBy { it.subject }

        val grab = requireNotNull(pending.getValue("Grab order").possibleDuplicate)
        assertThat(grab.transactionId).isEqualTo(PHOTO_RECEIPT)
        assertThat(grab.merchantName).isEqualTo("Grab")
        assertThat(grab.amount).isEqualTo("23.5000")
        assertThat(grab.source).isEqualTo("receipt")

        // Another user's RM 15 lunch, another currency, and a purchase three days away never match.
        assertThat(pending.getValue("Lunch").possibleDuplicate).isNull()
        assertThat(pending.getValue("Singapore order").possibleDuplicate).isNull()
        assertThat(pending.getValue("Old order").possibleDuplicate).isNull()
        Unit
    }

    @Test
    fun `only pending receipts are checked`() = runBlocking {
        val skipped = extractions.list(USER, EmailExtractionStatus.skipped).collectList().awaitSingle()
        assertThat(skipped.single().possibleDuplicate).isNull()
        Unit
    }

    companion object {
        private val USER = UUID.fromString("10000000-0000-0000-0000-000000000001")
        private val PHOTO_RECEIPT = UUID.fromString("30000000-0000-0000-0000-000000000001")

        private const val SEED_SQL = """
            INSERT INTO users(id,email,password_hash,full_name) VALUES
              ('10000000-0000-0000-0000-000000000001','dup@test.invalid','hash','Dup Tester'),
              ('10000000-0000-0000-0000-000000000002','other@test.invalid','hash','Other User');
            INSERT INTO merchants(id,name,canonical) VALUES
              ('20000000-0000-0000-0000-000000000001','Grab','grab-dup-test')
            ON CONFLICT (id) DO NOTHING;
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,merchant_id,description,source,occurred_at) VALUES
              -- 16 hours before the email: the closest match.
              ('30000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001',23.5000,'MYR',23.5000,1,
               '20000000-0000-0000-0000-000000000001',NULL,'receipt','2026-12-09T20:00:00Z'),
              -- 30 hours after: inside the window but further away.
              ('30000000-0000-0000-0000-000000000002','10000000-0000-0000-0000-000000000001',23.5000,'MYR',23.5000,1,
               NULL,'GRAB*FOOD KL','statement','2026-12-11T18:00:00Z'),
              -- Three days before: outside the window.
              ('30000000-0000-0000-0000-000000000003','10000000-0000-0000-0000-000000000001',99.0000,'MYR',99.0000,1,
               NULL,'Old order','manual','2026-12-07T12:00:00Z'),
              -- Same amount and day, but another user's.
              ('30000000-0000-0000-0000-000000000004','10000000-0000-0000-0000-000000000002',15.0000,'MYR',15.0000,1,
               NULL,'Lunch','manual','2026-12-10T12:00:00Z');
            INSERT INTO email_extractions(user_id,gmail_message_id,sender,subject,received_at,merchant_name,amount,currency,occurred_at,status) VALUES
              ('10000000-0000-0000-0000-000000000001','m1','receipts@grab.com','Grab order','2026-12-10T12:05:00Z','Grab',23.5000,'MYR','2026-12-10T12:00:00Z','pending'),
              ('10000000-0000-0000-0000-000000000001','m2','shop@example.com','Lunch','2026-12-10T12:05:00Z','Kopitiam',15.0000,'MYR','2026-12-10T12:00:00Z','pending'),
              ('10000000-0000-0000-0000-000000000001','m3','shop@example.sg','Singapore order','2026-12-10T12:05:00Z','Grab',23.5000,'SGD','2026-12-10T12:00:00Z','pending'),
              ('10000000-0000-0000-0000-000000000001','m4','shop@example.com','Old order','2026-12-10T12:05:00Z','Shop',99.0000,'MYR','2026-12-10T12:00:00Z','pending'),
              ('10000000-0000-0000-0000-000000000001','m5','receipts@grab.com','Skipped order','2026-12-10T12:05:00Z','Grab',23.5000,'MYR','2026-12-10T12:00:00Z','skipped');
        """

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_gmail_duplicate_test")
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
