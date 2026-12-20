package com.duit.review

import com.duit.anomaly.AnomalyAlertResponse
import com.duit.anomaly.AnomalyEvidenceService
import com.duit.anomaly.AnomalyFeatureVector
import com.duit.anomaly.AnomalyStatus
import com.duit.anomaly.AnomalyTransactionPostWriteProcessor
import com.duit.transaction.Transaction
import com.duit.privacy.DeletionMarkerStore
import com.duit.transaction.TransactionSummaryRepository
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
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
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class ReviewInboxIntegrationTest {
    @Autowired private lateinit var databaseClient: DatabaseClient
    @Autowired private lateinit var review: ReviewService
    @Autowired private lateinit var summaries: TransactionSummaryRepository
    @Autowired private lateinit var evidence: AnomalyEvidenceService
    @Autowired private lateinit var anomalyProcessor: AnomalyTransactionPostWriteProcessor
    @MockkBean private lateinit var deletionMarkerStore: DeletionMarkerStore

    @BeforeEach
    fun seed() = runBlocking {
        every { deletionMarkerStore.isMarked(any()) } returns Mono.just(false)
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `suggests the same purchase twice and a likely transfer, and remembers a no`() = runBlocking {
        val items = review.list(USER, NOW)
        val duplicate = items.single { it.type == "same_purchase" }
        assertThat(duplicate.transactions.map { it.id }).containsExactlyInAnyOrder(GRAB_RECEIPT, GRAB_STATEMENT)
        assertThat(items.single { it.type == "maybe_transfer" }.transactions.single().id).isEqualTo(DUITNOW)
        // Already in the Transfer category, so it is neither suggested nor counted.
        assertThat(items.flatMap { it.transactions }.map { it.id }).doesNotContain(IBG)

        review.dismiss(USER, duplicate.key)
        assertThat(review.list(USER, NOW).map { it.type }).containsExactly("maybe_transfer")
        Unit
    }

    @Test
    fun `transfers are left out of spending`() = runBlocking {
        val total = summaries.total(USER, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z")).awaitSingle()
        // 23.50 + 23.50 + 100 (not yet marked a transfer) + 10 + 20 + 30 + 40 + 250; the IBG 500 is a transfer.
        assertThat(total.total).isEqualByComparingTo(BigDecimal("497.0000"))
        Unit
    }

    @Test
    fun `alerts carry the usual range and biggest recent purchase in plain numbers`() = runBlocking {
        val found = requireNotNull(evidence.withEvidence(USER, listOf(alert(BIG_DINNER))).single().evidence)
        assertThat(found.usualLow).isEqualTo("17.50")
        assertThat(found.usualHigh).isEqualTo("32.50")
        assertThat(found.basedOn).isEqualTo(4)
        assertThat(found.biggestRecent).isEqualTo("40.00")
        assertThat(found.forFriends).isNull()
        Unit
    }

    @Test
    fun `transfers are not scored, and an alert steps back once friends share the bill or it becomes a transfer`() = runBlocking {
        anomalyProcessor.process(saved(IBG, "500", "2026-12-11T10:00:00Z", sql("SELECT id FROM categories WHERE name = 'Transfer' AND is_system")))
        anomalyProcessor.process(saved(DUITNOW, "100", "2026-12-11T09:00:00Z", null))
        assertThat(sql("SELECT COUNT(*)::text FROM anomaly_transaction_scores WHERE transaction_id = '$IBG'")).isEqualTo("0")
        assertThat(sql("SELECT COUNT(*)::text FROM anomaly_transaction_scores WHERE transaction_id = '$DUITNOW'")).isEqualTo("1")

        val alerts = listOf(alert(BIG_DINNER), alert(DUITNOW))
        assertThat(evidence.current(USER, alerts).map { it.transactionId }).containsExactly(BIG_DINNER, DUITNOW)

        // Friends take 235 of the 250 dinner, leaving 15, inside the usual 17.50 to 32.50; the DuitNow line becomes a transfer.
        databaseClient.sql(
            """
            INSERT INTO bills(id,owner_user_id,share_token,currency,subtotal,total_amount,expires_at,source_transaction_id,source_transaction_occurred_at)
            VALUES ('52000000-0000-0000-0000-000000000001','$USER','review-bill','MYR',250,250,'2027-01-01T00:00:00Z','$BIG_DINNER','2026-12-12T20:00:00Z');
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed) VALUES
              ('52000000-0000-0000-0000-000000000001','Mei','review-p1',120),
              ('52000000-0000-0000-0000-000000000001','Arjun','review-p2',115);
            UPDATE transactions SET category_id = (SELECT id FROM categories WHERE name = 'Transfer' AND is_system) WHERE id = '$DUITNOW';
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()

        assertThat(evidence.current(USER, alerts)).isEmpty()
        // Alerts already answered stay in the history.
        assertThat(evidence.current(USER, alerts.map { it.copy(status = AnomalyStatus.dismissed) })).hasSize(2)
        Unit
    }

    private suspend fun sql(query: String): String? =
        databaseClient.sql(query).map { row, _ -> row.get(0).toString() }.one().awaitSingleOrNull()

    private fun saved(id: UUID, amount: String, at: String, categoryId: String?) = Transaction(
        id = id, userId = USER, amount = BigDecimal(amount), currency = "MYR", amountMyr = BigDecimal(amount),
        fxRate = BigDecimal.ONE, merchantId = null, categoryId = categoryId?.let(UUID::fromString),
        description = null, source = "statement", occurredAt = Instant.parse(at)
    )

    private fun alert(transactionId: UUID) = AnomalyAlertResponse(
        id = UUID.randomUUID(), transactionId = transactionId, title = "", amount = "250.00", currency = "MYR",
        merchantName = "", categoryName = "Food & Dining", reason = "", explanation = "",
        anomalyScore = BigDecimal.ONE, threshold = BigDecimal.ONE, features = AnomalyFeatureVector(),
        status = AnomalyStatus.pending, createdAt = NOW
    )

    companion object {
        private val NOW: Instant = Instant.parse("2026-12-15T00:00:00Z")
        private val USER = UUID.fromString("12000000-0000-0000-0000-000000000001")
        private val GRAB_RECEIPT = UUID.fromString("32000000-0000-0000-0000-000000000001")
        private val GRAB_STATEMENT = UUID.fromString("32000000-0000-0000-0000-000000000002")
        private val DUITNOW = UUID.fromString("32000000-0000-0000-0000-000000000003")
        private val IBG = UUID.fromString("32000000-0000-0000-0000-000000000004")
        private val BIG_DINNER = UUID.fromString("32000000-0000-0000-0000-000000000009")

        private const val SEED_SQL = """
            INSERT INTO users(id,email,password_hash,full_name) VALUES
              ('12000000-0000-0000-0000-000000000001','review@test.invalid','hash','Review Tester');
            INSERT INTO merchants(id,name,canonical) VALUES
              ('22000000-0000-0000-0000-000000000001','Grab','grab-review-test') ON CONFLICT (id) DO NOTHING;
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,merchant_id,category_id,description,source,occurred_at) VALUES
              ('32000000-0000-0000-0000-000000000001','12000000-0000-0000-0000-000000000001',23.50,'MYR',23.50,1,'22000000-0000-0000-0000-000000000001',NULL,NULL,'receipt','2026-12-09T20:00:00Z'),
              ('32000000-0000-0000-0000-000000000002','12000000-0000-0000-0000-000000000001',23.50,'MYR',23.50,1,NULL,NULL,'GRAB*FOOD KL','statement','2026-12-10T18:00:00Z'),
              ('32000000-0000-0000-0000-000000000003','12000000-0000-0000-0000-000000000001',100,'MYR',100,1,NULL,NULL,'DUITNOW TRF ALEX TAN','statement','2026-12-11T09:00:00Z'),
              ('32000000-0000-0000-0000-000000000004','12000000-0000-0000-0000-000000000001',500,'MYR',500,1,NULL,(SELECT id FROM categories WHERE name='Transfer'),'IBG TRANSFER TO SAVINGS','statement','2026-12-11T10:00:00Z'),
              ('32000000-0000-0000-0000-000000000005','12000000-0000-0000-0000-000000000001',10,'MYR',10,1,NULL,(SELECT id FROM categories WHERE name='Food & Dining'),'Lunch','manual','2026-12-01T12:00:00Z'),
              ('32000000-0000-0000-0000-000000000006','12000000-0000-0000-0000-000000000001',20,'MYR',20,1,NULL,(SELECT id FROM categories WHERE name='Food & Dining'),'Lunch','manual','2026-12-02T12:00:00Z'),
              ('32000000-0000-0000-0000-000000000007','12000000-0000-0000-0000-000000000001',30,'MYR',30,1,NULL,(SELECT id FROM categories WHERE name='Food & Dining'),'Lunch','manual','2026-12-03T12:00:00Z'),
              ('32000000-0000-0000-0000-000000000008','12000000-0000-0000-0000-000000000001',40,'MYR',40,1,NULL,(SELECT id FROM categories WHERE name='Food & Dining'),'Lunch','manual','2026-12-04T12:00:00Z'),
              ('32000000-0000-0000-0000-000000000009','12000000-0000-0000-0000-000000000001',250,'MYR',250,1,NULL,(SELECT id FROM categories WHERE name='Food & Dining'),'Big dinner','manual','2026-12-12T20:00:00Z');
        """

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_review_test")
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
