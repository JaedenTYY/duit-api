package com.duit.privacy

import com.duit.bill.BillSplitService
import com.duit.ratelimit.ConcurrencyDecision
import com.duit.ratelimit.RateLimitIdentityHasher
import com.duit.ratelimit.RateLimitProperties
import com.duit.ratelimit.RateLimitStore
import com.duit.ratelimit.testRateLimitKey
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.reactive.TransactionalOperator
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class AccountDeletionDatabaseIntegrationTest {
    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Autowired
    private lateinit var repository: AccountDeletionRepository

    @Autowired
    private lateinit var exportRepository: PrivacyExportRepository

    @Autowired
    private lateinit var transaction: TransactionalOperator

    @Autowired
    private lateinit var bills: BillSplitService

    @BeforeEach
    fun seed() = runBlocking {
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `deletion graph removes every user A record while preserving user B and shared catalogues`() = runBlocking {
        val userBBefore = userOwnedCounts(USER_B)
        val userBFingerprintsBefore = userOwnedFingerprints(USER_B)
        val categoriesBefore = count("categories")
        val merchantsBefore = count("merchants")

        val result = transaction.transactional(repository.deleteGraph(USER_A)).awaitSingle()

        assertThat(result.users).isEqualTo(1)
        assertThat(result.receiptExtractions).isEqualTo(1)
        assertThat(result.insights).isEqualTo(1)
        assertThat(result.anomalyAlerts).isEqualTo(1)
        assertThat(result.transactions).isEqualTo(1)
        assertThat(userOwnedCounts(USER_A).values).allMatch { it == 0L }
        assertThat(userOwnedCounts(USER_B)).isEqualTo(userBBefore)
        assertThat(userOwnedFingerprints(USER_B)).isEqualTo(userBFingerprintsBefore)
        assertThat(count("categories")).isEqualTo(categoriesBefore)
        assertThat(count("merchants")).isEqualTo(merchantsBefore)
        assertThat(scalar("SELECT COUNT(*) FROM bills WHERE share_token = 'share-a'"))
            .isZero()
        assertThat(scalar("SELECT COUNT(*) FROM bill_participants WHERE participant_token = 'participant-a'"))
            .isZero()
        assertThat(scalar("SELECT COUNT(*) FROM receipt_extractions WHERE transaction_id = '$TX_A'"))
            .isZero()
        assertThat(scalar("SELECT COUNT(*) FROM receipt_items WHERE transaction_id = '$TX_A'"))
            .isZero()
        assertThat(scalar("SELECT COUNT(*) FROM statement_rows WHERE transaction_id = '$TX_A'"))
            .isZero()
        assertThat(scalar("SELECT COUNT(*) FROM email_extractions WHERE transaction_id = '$TX_A'"))
            .isZero()
        Unit
    }

    @Test
    fun `exported habits and insight schedules are scoped to the account owner`() = runBlocking {
        val alice = exportRepository.profile(USER_A).awaitSingle()
        val bob = exportRepository.profile(USER_B).awaitSingle()
        assertThat(alice.financialHabits?.primaryGoal?.name).isEqualTo("SAVE")
        assertThat(bob.financialHabits?.primaryGoal?.name).isEqualTo("TRACK")
        assertThat(alice.weeklyInsightSchedule?.timeZone).isEqualTo("Asia/Kuala_Lumpur")
        assertThat(alice.weeklyInsightSchedule?.enabled).isTrue()
        assertThat(bob.weeklyInsightSchedule?.timeZone).isEqualTo("Asia/Jakarta")
        assertThat(bob.weeklyInsightSchedule?.enabled).isFalse()
        Unit
    }

    @Test
    fun `failure after deletion graph rolls back every table`() = runBlocking {
        val before = userOwnedCounts(USER_A)

        assertThatThrownBy {
            transaction.transactional(
                repository.deleteGraph(USER_A)
                    .then(Mono.error<AccountDeletionCounts>(IllegalStateException("injected")))
            ).block()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessage("injected")

        assertThat(userOwnedCounts(USER_A)).isEqualTo(before)
        assertThat(scalar("SELECT COUNT(*) FROM users WHERE id = '$USER_A'"))
            .isEqualTo(1)
        Unit
    }

    @Test
    fun `expired owner bill survives privacy lifecycle cleanup without the QR added for its payer`() = runBlocking {
        databaseClient.sql(
            "UPDATE bills SET status = 'expired', expires_at = '2020-01-01T00:00:00Z' WHERE id = '71000000-0000-0000-0000-000000000011'"
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql("UPDATE bills SET expires_at = '2099-01-01T00:00:00Z' WHERE owner_user_id = '$USER_B'")
            .fetch().rowsUpdated().awaitSingle()
        val before = userOwnedFingerprints(USER_A)
        val exportService = mockk<PrivacyExportService>()
        val store = mockk<RateLimitStore>()
        every { exportService.cleanupStaleFiles() } returns Mono.just(0L)
        every { store.acquireLease(any(), 1, any(), any()) } returns Mono.just(
            ConcurrencyDecision(true, 1, Duration.ZERO)
        )
        every { store.releaseLease(any(), any()) } returns Mono.just(true)
        val rateLimitProperties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey("privacy-lifecycle")
        )
        val scheduler = PrivacyLifecycleScheduler(
            exportService,
            bills,
            store,
            RateLimitIdentityHasher(rateLimitProperties),
            PrivacyProperties()
        )

        scheduler.cleanupOnce().awaitSingleOrNull()

        assertThat(userOwnedFingerprints(USER_A)).isEqualTo(before + ("bill_payer_qrs" to emptyList()))
        assertThat(userOwnedCounts(USER_B)).containsEntry("bill_payer_qrs", 1L) // that split is still open
        assertThat(scalar("SELECT COUNT(*) FROM bills WHERE id = '71000000-0000-0000-0000-000000000011'"))
            .isEqualTo(1)
        assertThat(scalar("SELECT COUNT(*) FROM bill_items WHERE bill_id = '71000000-0000-0000-0000-000000000011'"))
            .isEqualTo(1)
        assertThat(scalar("SELECT COUNT(*) FROM bill_participants WHERE bill_id = '71000000-0000-0000-0000-000000000011'"))
            .isEqualTo(1)
        Unit
    }

    @Test
    fun `statement and bill child export queries stream beyond configured fetch size`() = runBlocking {
        databaseClient.sql(
            """
            INSERT INTO statement_rows(
                id, upload_id, user_id, source_row_index, row_hash, occurred_at, description, merchant_name,
                amount, currency, direction, categorisation_confidence, status
            )
            SELECT gen_random_uuid(), '79000000-0000-0000-0000-000000000019', '$USER_A',
                   series, lpad(series::text, 64, '0'),
                   '2026-02-01T00:00:00Z'::timestamptz + (series || ' seconds')::interval,
                   'Stress row ' || series, 'Stress merchant ' || series,
                   1.0000, 'MYR', 'debit', 'HIGH', 'pending'
            FROM generate_series(1, :recordCount) AS series
            """.trimIndent()
        ).bind("recordCount", STRESS_CHILD_RECORDS).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            INSERT INTO bill_items(id, bill_id, name, quantity, unit_price, line_total)
            SELECT gen_random_uuid(), '71000000-0000-0000-0000-000000000011',
                   'Stress item ' || series, 1.0000, 1.0000, 1.0000
            FROM generate_series(1, :recordCount) AS series
            """.trimIndent()
        ).bind("recordCount", STRESS_CHILD_RECORDS).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            INSERT INTO bill_participants(
                id, bill_id, display_name, participant_token, subtotal_share,
                tax_share, service_charge_share, total_owed
            )
            SELECT gen_random_uuid(), '71000000-0000-0000-0000-000000000011',
                   'Stress participant ' || series, 'stress-participant-' || series,
                   1.0000, 0.0000, 0.0000, 1.0000
            FROM generate_series(1, :recordCount) AS series
            """.trimIndent()
        ).bind("recordCount", STRESS_CHILD_RECORDS).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            WITH items AS (
                SELECT id, bill_id, row_number() OVER (ORDER BY name) AS position
                FROM bill_items
                WHERE bill_id = '71000000-0000-0000-0000-000000000011' AND name LIKE 'Stress item %'
            ), participants AS (
                SELECT id, row_number() OVER (ORDER BY display_name) AS position
                FROM bill_participants
                WHERE bill_id = '71000000-0000-0000-0000-000000000011'
                  AND display_name LIKE 'Stress participant %'
            )
            INSERT INTO bill_item_claims(id, bill_id, participant_id, bill_item_id, allocated_amount)
            SELECT gen_random_uuid(), items.bill_id, participants.id, items.id, 1.0000
            FROM items JOIN participants USING (position)
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()

        assertThat(exportRepository.statementRows(USER_A).count().awaitSingle())
            .isEqualTo(STRESS_CHILD_RECORDS + 1L)
        assertThat(exportRepository.billItems(USER_A).count().awaitSingle())
            .isEqualTo(STRESS_CHILD_RECORDS + 1L)
        assertThat(exportRepository.billParticipants(USER_A).count().awaitSingle())
            .isEqualTo(STRESS_CHILD_RECORDS + 1L)
        assertThat(exportRepository.billItemClaims(USER_A).count().awaitSingle())
            .isEqualTo(STRESS_CHILD_RECORDS + 1L)
        Unit
    }

    @Test
    fun `personal data lifecycle registry classifies every current persistence table`() = runBlocking {
        val registeredTables = PERSONAL_DATA_TABLES.associateBy { it.table }
        val applicationTables = applicationTables()
        val directOwnershipColumns = directOwnershipColumns()

        assertEquals(
            applicationTables,
            registeredTables.keys.toSet(),
            "Every current application table must have an explicit privacy lifecycle classification"
        )
        assertEquals(
            PERSONAL_DATA_TABLES
                .filter { it.ownershipColumn != null }
                .map { it.table }
                .toSet(),
            directOwnershipColumns.keys.toSet(),
            "Every table with a direct user ownership column must be classified as direct user-owned data"
        )
        PERSONAL_DATA_TABLES
            .filter { it.ownershipColumn != null }
            .forEach { classification ->
                assertThat(directOwnershipColumns[classification.table])
                    .describedAs("${classification.table} must keep the registered direct ownership column")
                    .isEqualTo(classification.ownershipColumn)
            }
        assertThat(PERSONAL_DATA_TABLES.mapNotNull { it.exportEntry }.distinct())
            .describedAs("Export-required personal data tables must map to the documented ZIP entries")
            .containsExactlyInAnyOrder(*EXPORT_REQUIRED_ENTRIES.toTypedArray())
        assertThat(
            PERSONAL_DATA_TABLES
                .filter { it.lifecycle == PersonalDataLifecycle.GLOBAL_OR_SHARED }
                .map { it.table }
        ).containsExactlyInAnyOrder(
            "categories", "merchants", "legal_documents", "system_request_counts", "system_errors"
        )
        Unit
    }

    private suspend fun userOwnedCounts(userId: UUID): Map<String, Long> = linkedMapOf(
        "user_financial_habits" to scalar("SELECT COUNT(*) FROM user_financial_habits WHERE user_id = '$userId'"),
        "users" to scalar("SELECT COUNT(*) FROM users WHERE id = '$userId'"),
        "transactions" to scalar("SELECT COUNT(*) FROM transactions WHERE user_id = '$userId'"),
        "weekly_insight_schedules" to scalar("SELECT COUNT(*) FROM weekly_insight_schedules WHERE user_id = '$userId'"),
        "insights" to scalar("SELECT COUNT(*) FROM insights WHERE user_id = '$userId'"),
        "anomaly_alerts" to scalar("SELECT COUNT(*) FROM anomaly_alerts WHERE user_id = '$userId'"),
        "anomaly_transaction_scores" to scalar("SELECT COUNT(*) FROM anomaly_transaction_scores WHERE user_id = '$userId'"),
        "receipt_extractions" to scalar("SELECT COUNT(*) FROM receipt_extractions WHERE user_id = '$userId'"),
        "receipt_items" to scalar("SELECT COUNT(*) FROM receipt_items i JOIN receipt_extractions r ON r.id=i.receipt_extraction_id WHERE r.user_id = '$userId'"),
        "payment_qr_profiles" to scalar("SELECT COUNT(*) FROM payment_qr_profiles WHERE user_id = '$userId'"),
        "bills" to scalar("SELECT COUNT(*) FROM bills WHERE owner_user_id = '$userId'"),
        "bill_items" to scalar("SELECT COUNT(*) FROM bill_items i JOIN bills b ON b.id=i.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_participants" to scalar("SELECT COUNT(*) FROM bill_participants p JOIN bills b ON b.id=p.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_item_claims" to scalar("SELECT COUNT(*) FROM bill_item_claims c JOIN bill_participants p ON p.id=c.participant_id JOIN bills b ON b.id=p.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_payer_qrs" to scalar("SELECT COUNT(*) FROM bill_payer_qrs q JOIN bills b ON b.id=q.bill_id WHERE b.owner_user_id = '$userId'"),
        "anomaly_models" to scalar("SELECT COUNT(*) FROM anomaly_models WHERE user_id = '$userId'"),
        "gmail_source_tombstones" to scalar("SELECT COUNT(*) FROM gmail_source_tombstones WHERE user_id = '$userId'"),
        "financial_idempotency_records" to scalar("SELECT COUNT(*) FROM financial_idempotency_records WHERE user_id = '$userId'"),
        "statement_uploads" to scalar("SELECT COUNT(*) FROM statement_uploads WHERE user_id = '$userId'"),
        "statement_rows" to scalar("SELECT COUNT(*) FROM statement_rows r JOIN statement_uploads u ON u.id=r.upload_id WHERE u.user_id = '$userId'"),
        "gmail_connections" to scalar("SELECT COUNT(*) FROM gmail_connections WHERE user_id = '$userId'"),
        "drive_connections" to scalar("SELECT COUNT(*) FROM drive_connections WHERE user_id = '$userId'"),
        "user_legal_acceptances" to scalar("SELECT COUNT(*) FROM user_legal_acceptances WHERE user_id = '$userId'"),
        "user_consent_events" to scalar("SELECT COUNT(*) FROM user_consent_events WHERE user_id = '$userId'"),
        "email_extractions" to scalar("SELECT COUNT(*) FROM email_extractions WHERE user_id = '$userId'"),
        "user_merchant_category_preferences" to scalar("SELECT COUNT(*) FROM user_merchant_category_preferences WHERE user_id = '$userId'")
    )

    private suspend fun userOwnedFingerprints(userId: UUID): Map<String, List<String>> = linkedMapOf(
        "users" to fingerprints("SELECT * FROM users WHERE id = '$userId'"),
        "transactions" to fingerprints("SELECT * FROM transactions WHERE user_id = '$userId'"),
        "weekly_insight_schedules" to fingerprints("SELECT * FROM weekly_insight_schedules WHERE user_id = '$userId'"),
        "insights" to fingerprints("SELECT * FROM insights WHERE user_id = '$userId'"),
        "anomaly_alerts" to fingerprints("SELECT * FROM anomaly_alerts WHERE user_id = '$userId'"),
        "anomaly_transaction_scores" to fingerprints("SELECT * FROM anomaly_transaction_scores WHERE user_id = '$userId'"),
        "receipt_extractions" to fingerprints("SELECT * FROM receipt_extractions WHERE user_id = '$userId'"),
        "receipt_items" to fingerprints("SELECT i.* FROM receipt_items i JOIN receipt_extractions r ON r.id=i.receipt_extraction_id WHERE r.user_id = '$userId'"),
        "payment_qr_profiles" to fingerprints("SELECT * FROM payment_qr_profiles WHERE user_id = '$userId'"),
        "bills" to fingerprints("SELECT * FROM bills WHERE owner_user_id = '$userId'"),
        "bill_items" to fingerprints("SELECT i.* FROM bill_items i JOIN bills b ON b.id=i.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_participants" to fingerprints("SELECT p.* FROM bill_participants p JOIN bills b ON b.id=p.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_item_claims" to fingerprints("SELECT c.* FROM bill_item_claims c JOIN bill_participants p ON p.id=c.participant_id JOIN bills b ON b.id=p.bill_id WHERE b.owner_user_id = '$userId'"),
        "bill_payer_qrs" to fingerprints("SELECT q.* FROM bill_payer_qrs q JOIN bills b ON b.id=q.bill_id WHERE b.owner_user_id = '$userId'"),
        "anomaly_models" to fingerprints("SELECT * FROM anomaly_models WHERE user_id = '$userId'"),
        "gmail_source_tombstones" to fingerprints("SELECT * FROM gmail_source_tombstones WHERE user_id = '$userId'"),
        "financial_idempotency_records" to fingerprints("SELECT * FROM financial_idempotency_records WHERE user_id = '$userId'"),
        "statement_uploads" to fingerprints("SELECT * FROM statement_uploads WHERE user_id = '$userId'"),
        "statement_rows" to fingerprints("SELECT r.* FROM statement_rows r JOIN statement_uploads u ON u.id=r.upload_id WHERE u.user_id = '$userId'"),
        "gmail_connections" to fingerprints("SELECT * FROM gmail_connections WHERE user_id = '$userId'"),
        "drive_connections" to fingerprints("SELECT * FROM drive_connections WHERE user_id = '$userId'"),
        "user_legal_acceptances" to fingerprints("SELECT * FROM user_legal_acceptances WHERE user_id = '$userId'"),
        "user_consent_events" to fingerprints("SELECT * FROM user_consent_events WHERE user_id = '$userId'"),
        "email_extractions" to fingerprints("SELECT * FROM email_extractions WHERE user_id = '$userId'"),
        "user_merchant_category_preferences" to fingerprints("SELECT * FROM user_merchant_category_preferences WHERE user_id = '$userId'")
    )

    private suspend fun fingerprints(query: String): List<String> = databaseClient.sql(
        "SELECT md5(row_to_json(owned_row)::text) AS fingerprint FROM ($query) owned_row ORDER BY fingerprint"
    )
        .map { row, _ -> requireNotNull(row.get("fingerprint", String::class.java)) }
        .all()
        .collectList()
        .awaitSingle()

    private suspend fun count(table: String): Long {
        require(table in setOf("categories", "merchants"))
        return scalar("SELECT COUNT(*) FROM $table")
    }

    private suspend fun applicationTables(): Set<String> = databaseClient.sql(
        """
        SELECT table_name
        FROM information_schema.tables
        WHERE table_schema = 'public'
          AND table_type = 'BASE TABLE'
          AND table_name <> 'flyway_schema_history'
        ORDER BY table_name
        """.trimIndent()
    )
        .map { row, _ -> requireNotNull(row.get("table_name", String::class.java)) }
        .all()
        .collectList()
        .awaitSingle()
        .toSet()

    private suspend fun directOwnershipColumns(): Map<String, String> = databaseClient.sql(
        """
        SELECT c.table_name, c.column_name
        FROM information_schema.columns c
        JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
        WHERE c.table_schema = 'public'
          AND t.table_type = 'BASE TABLE' -- views such as transaction_spending store nothing
          AND c.column_name IN ('user_id', 'owner_user_id')
        ORDER BY c.table_name, c.column_name
        """.trimIndent()
    )
        .map { row, _ ->
            requireNotNull(row.get("table_name", String::class.java)) to
                requireNotNull(row.get("column_name", String::class.java))
        }
        .all()
        .collectList()
        .awaitSingle()
        .toMap()

    private suspend fun scalar(sql: String): Long = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, java.lang.Long::class.java)).toLong() }
        .one()
        .awaitSingle()

    private data class PersonalDataTable(
        val table: String,
        val lifecycle: PersonalDataLifecycle,
        val ownershipColumn: String? = null,
        val exportEntry: String? = null
    )

    private enum class PersonalDataLifecycle {
        ACCOUNT_ROOT,
        DIRECT_USER_OWNED,
        INDIRECT_CASCADE_OWNED,
        DELETION_ONLY_INFRASTRUCTURE,
        GLOBAL_OR_SHARED
    }

    companion object {
        private val USER_A = UUID.fromString("10000000-0000-0000-0000-000000000001")
        private val USER_B = UUID.fromString("20000000-0000-0000-0000-000000000002")
        private val MERCHANT = UUID.fromString("30000000-0000-0000-0000-000000000003")
        private val TX_A = UUID.fromString("40000000-0000-0000-0000-000000000004")
        private val TX_B = UUID.fromString("50000000-0000-0000-0000-000000000005")
        private const val STRESS_CHILD_RECORDS = 550

        private val SEED_SQL = """
            DO ${'$'}seed${'$'}
            DECLARE food UUID;
            BEGIN
              SELECT id INTO food FROM categories WHERE name = 'Food & Dining';
              INSERT INTO users(id,email,password_hash,full_name) VALUES
                ('$USER_A','a@example.test','hash-a','User A'),
                ('$USER_B','b@example.test','hash-b','User B');
              INSERT INTO user_financial_habits(user_id,primary_goal) VALUES
                ('$USER_A','SAVE'), ('$USER_B','TRACK');
              INSERT INTO merchants(id,name,canonical,category_id) VALUES
                ('$MERCHANT','Shared merchant','item7sharedmerchant',food)
                ON CONFLICT (id) DO NOTHING;
              INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,merchant_id,category_id,description,source,occurred_at) VALUES
                ('$TX_A','$USER_A',10.0000,'MYR',10.0000,1.000000,'$MERCHANT',food,'A transaction','manual','2026-01-01T00:00:00Z'),
                ('$TX_B','$USER_B',20.0000,'MYR',20.0000,1.000000,'$MERCHANT',food,'B transaction','manual','2026-01-02T00:00:00Z');
              INSERT INTO insights(id,user_id,period_start,period_end,content) VALUES
                ('61000000-0000-0000-0000-000000000001','$USER_A','2026-01-01','2026-01-07','{}'),
                ('62000000-0000-0000-0000-000000000002','$USER_B','2026-01-01','2026-01-07','{}');
              INSERT INTO anomaly_alerts(id,user_id,transaction_id,transaction_occurred_at,anomaly_score,threshold,features,status) VALUES
                ('63000000-0000-0000-0000-000000000003','$USER_A','$TX_A','2026-01-01T00:00:00Z',0.8,0.9,'{}','pending'),
                ('64000000-0000-0000-0000-000000000004','$USER_B','$TX_B','2026-01-02T00:00:00Z',0.7,0.9,'{}','pending');
              INSERT INTO anomaly_transaction_scores(transaction_id,transaction_occurred_at,user_id,algorithm,model_version,anomaly_score,threshold,cold_start,is_anomaly,features,title,explanation,alert_id) VALUES
                ('$TX_A','2026-01-01T00:00:00Z','$USER_A','streaming-half-space-trees',1,0.8,0.9,false,false,'{}','A','A explanation','63000000-0000-0000-0000-000000000003'),
                ('$TX_B','2026-01-02T00:00:00Z','$USER_B','streaming-half-space-trees',1,0.7,0.9,false,false,'{}','B','B explanation','64000000-0000-0000-0000-000000000004');
              INSERT INTO receipt_extractions(id,user_id,transaction_id,transaction_occurred_at,raw_ocr_text,extracted_data,confidence,status) VALUES
                ('65000000-0000-0000-0000-000000000005','$USER_A','$TX_A','2026-01-01T00:00:00Z','sensitive A','{}','high','confirmed'),
                ('66000000-0000-0000-0000-000000000006','$USER_B','$TX_B','2026-01-02T00:00:00Z','sensitive B','{}','high','confirmed');
              INSERT INTO receipt_items(id,receipt_extraction_id,transaction_id,transaction_occurred_at,name,quantity,unit_price,line_total) VALUES
                ('67000000-0000-0000-0000-000000000007','65000000-0000-0000-0000-000000000005','$TX_A','2026-01-01T00:00:00Z','A item',1,10,10),
                ('68000000-0000-0000-0000-000000000008','66000000-0000-0000-0000-000000000006','$TX_B','2026-01-02T00:00:00Z','B item',1,20,20);
              INSERT INTO payment_qr_profiles(id,user_id,provider,display_name,qr_payload) VALUES
                ('69000000-0000-0000-0000-000000000009','$USER_A','bank','A QR','payload-a'),
                ('70000000-0000-0000-0000-000000000010','$USER_B','bank','B QR','payload-b');
              INSERT INTO bills(id,owner_user_id,merchant_name,share_token,currency,subtotal,total_amount,expires_at,payment_qr_profile_id) VALUES
                ('71000000-0000-0000-0000-000000000011','$USER_A','A bill','share-a','MYR',10,10,'2026-12-01T00:00:00Z','69000000-0000-0000-0000-000000000009'),
                ('72000000-0000-0000-0000-000000000012','$USER_B','B bill','share-b','MYR',20,20,'2026-12-01T00:00:00Z','70000000-0000-0000-0000-000000000010');
              INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total) VALUES
                ('73000000-0000-0000-0000-000000000013','71000000-0000-0000-0000-000000000011','A item',1,10,10),
                ('74000000-0000-0000-0000-000000000014','72000000-0000-0000-0000-000000000012','B item',1,20,20);
              INSERT INTO bill_participants(id,bill_id,display_name,participant_token,total_owed) VALUES
                ('75000000-0000-0000-0000-000000000015','71000000-0000-0000-0000-000000000011','A guest','participant-a',10),
                ('76000000-0000-0000-0000-000000000016','72000000-0000-0000-0000-000000000012','B guest','participant-b',20);
              INSERT INTO bill_item_claims(id,bill_id,participant_id,bill_item_id,allocated_amount) VALUES
                ('77000000-0000-0000-0000-000000000017','71000000-0000-0000-0000-000000000011','75000000-0000-0000-0000-000000000015','73000000-0000-0000-0000-000000000013',10),
                ('78000000-0000-0000-0000-000000000018','72000000-0000-0000-0000-000000000012','76000000-0000-0000-0000-000000000016','74000000-0000-0000-0000-000000000014',20);
              INSERT INTO bill_payer_qrs(bill_id,participant_id,qr_image_url) VALUES
                ('71000000-0000-0000-0000-000000000011','75000000-0000-0000-0000-000000000015','data:image/png;base64,QQ=='),
                ('72000000-0000-0000-0000-000000000012','76000000-0000-0000-0000-000000000016','data:image/png;base64,Qg==');
              INSERT INTO weekly_insight_schedules(user_id,time_zone,enabled) VALUES
                ('$USER_A','Asia/Kuala_Lumpur',true),('$USER_B','Asia/Jakarta',false);
              INSERT INTO anomaly_models(user_id,state) VALUES ('$USER_A','{}'),('$USER_B','{}');
              INSERT INTO gmail_source_tombstones(user_id,gmail_message_id,reason) VALUES
                ('$USER_A','message-deleted-a','disconnect_delete'),
                ('$USER_B','message-deleted-b','disconnect_delete');
              INSERT INTO financial_idempotency_records(
                  user_id, operation, key_hash, request_hash, state, expires_at
              ) VALUES
                ('$USER_A','transaction.create',repeat('1',64),repeat('2',64),'in_progress','2026-01-02T00:00:00Z'),
                ('$USER_B','transaction.create',repeat('3',64),repeat('4',64),'in_progress','2026-01-02T00:00:00Z');
              INSERT INTO statement_uploads(id,user_id,file_name,file_hash) VALUES
                ('79000000-0000-0000-0000-000000000019','$USER_A','a.pdf',repeat('a',64)),
                ('80000000-0000-0000-0000-000000000020','$USER_B','b.pdf',repeat('b',64));
              INSERT INTO statement_rows(id,upload_id,user_id,source_row_index,row_hash,occurred_at,description,merchant_name,amount,currency,direction,suggested_category_id,status,transaction_id,transaction_occurred_at) VALUES
                ('81000000-0000-0000-0000-000000000021','79000000-0000-0000-0000-000000000019','$USER_A',0,repeat('c',64),'2026-01-01','A row','Shared merchant',10,'MYR','debit',food,'imported','$TX_A','2026-01-01T00:00:00Z'),
                ('82000000-0000-0000-0000-000000000022','80000000-0000-0000-0000-000000000020','$USER_B',0,repeat('d',64),'2026-01-02','B row','Shared merchant',20,'MYR','debit',food,'imported','$TX_B','2026-01-02T00:00:00Z');
              INSERT INTO gmail_connections(id,user_id,provider_email,encrypted_refresh_token,scopes) VALUES
                ('83000000-0000-0000-0000-000000000023','$USER_A','a@gmail.test','encrypted-a','gmail.readonly'),
                ('84000000-0000-0000-0000-000000000024','$USER_B','b@gmail.test','encrypted-b','gmail.readonly');
              INSERT INTO drive_connections(user_id,encrypted_refresh_token) VALUES
                ('$USER_A','encrypted-drive-a'),('$USER_B','encrypted-drive-b');
              INSERT INTO user_legal_acceptances(user_id,document_id,acceptance_type)
                SELECT u.id, d.id, 'accepted' FROM users u, legal_documents d
                WHERE u.id IN ('$USER_A','$USER_B') AND d.document_type = 'terms' AND d.language = 'en';
              INSERT INTO user_consent_events(user_id,processing_purpose,action,policy_version) VALUES
                ('$USER_A','receipt_scan','granted','1.0'),('$USER_B','receipt_scan','granted','1.0');
              INSERT INTO email_extractions(id,user_id,gmail_message_id,sender,subject,received_at,merchant_name,amount,currency,occurred_at,suggested_category_id,status,transaction_id,transaction_occurred_at) VALUES
                ('85000000-0000-0000-0000-000000000025','$USER_A','message-a','sender-a','subject-a','2026-01-01','Shared merchant',10,'MYR','2026-01-01',food,'confirmed','$TX_A','2026-01-01T00:00:00Z'),
                ('86000000-0000-0000-0000-000000000026','$USER_B','message-b','sender-b','subject-b','2026-01-02','Shared merchant',20,'MYR','2026-01-02',food,'confirmed','$TX_B','2026-01-02T00:00:00Z');
              INSERT INTO user_merchant_category_preferences(user_id,merchant_id,category_id,source) VALUES
                ('$USER_A','$MERCHANT',food,'EXPLICIT_API'),('$USER_B','$MERCHANT',food,'EXPLICIT_API');
            END
            ${'$'}seed${'$'};
        """.trimIndent()

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_privacy_deletion_test")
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

        private val EXPORT_REQUIRED_ENTRIES = listOf(
            "profile.json",
            "transactions.csv",
            "receipts.json",
            "receipt-items.json",
            "statement-imports.json",
            "statement-rows.json",
            "gmail.json",
            "bills.json",
            "bill-items.json",
            "bill-participants.json",
            "bill-item-claims.json",
            "split-groups.json",
            "split-group-members.json",
            "split-group-payments.json",
            "insights.json",
            "anomaly-data.json",
            "merchant-preferences.json",
            "payment-qr-profiles.json",
            "privacy-activity.json"
        )

        private val PERSONAL_DATA_TABLES = listOf(
            PersonalDataTable("users", PersonalDataLifecycle.ACCOUNT_ROOT, exportEntry = "profile.json"),
            PersonalDataTable("user_financial_habits", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "profile.json"),
            PersonalDataTable("transactions", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "transactions.csv"),
            PersonalDataTable("receipt_extractions", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "receipts.json"),
            PersonalDataTable("receipt_items", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED, exportEntry = "receipt-items.json"),
            PersonalDataTable("statement_uploads", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "statement-imports.json"),
            PersonalDataTable("statement_rows", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "statement-rows.json"),
            PersonalDataTable("gmail_connections", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "gmail.json"),
            // Holds only the encrypted token, which an export must never contain.
            PersonalDataTable("drive_connections", PersonalDataLifecycle.DELETION_ONLY_INFRASTRUCTURE, "user_id"),
            PersonalDataTable("email_extractions", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "gmail.json"),
            PersonalDataTable("gmail_source_tombstones", PersonalDataLifecycle.DELETION_ONLY_INFRASTRUCTURE, "user_id"),
            PersonalDataTable("financial_idempotency_records", PersonalDataLifecycle.DELETION_ONLY_INFRASTRUCTURE, "user_id"),
            PersonalDataTable("weekly_insight_schedules", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "profile.json"),
            PersonalDataTable("insights", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "insights.json"),
            PersonalDataTable("anomaly_alerts", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "anomaly-data.json"),
            PersonalDataTable("anomaly_transaction_scores", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "anomaly-data.json"),
            PersonalDataTable("anomaly_models", PersonalDataLifecycle.DELETION_ONLY_INFRASTRUCTURE, "user_id"),
            // Only ids of the user's own transactions ("not a duplicate"), all already in transactions.csv.
            PersonalDataTable("review_dismissals", PersonalDataLifecycle.DELETION_ONLY_INFRASTRUCTURE, "user_id"),
            PersonalDataTable("payment_qr_profiles", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "payment-qr-profiles.json"),
            PersonalDataTable("bills", PersonalDataLifecycle.DIRECT_USER_OWNED, "owner_user_id", "bills.json"),
            PersonalDataTable("bill_items", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED, exportEntry = "bill-items.json"),
            PersonalDataTable("bill_participants", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED, exportEntry = "bill-participants.json"),
            PersonalDataTable("bill_item_claims", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED, exportEntry = "bill-item-claims.json"),
            // A friend's QR, not the owner's own data, so it is not in the owner's export.
            PersonalDataTable("bill_payer_qrs", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED),
            PersonalDataTable("split_groups", PersonalDataLifecycle.DIRECT_USER_OWNED, "owner_user_id", "split-groups.json"),
            PersonalDataTable(
                "split_group_members",
                PersonalDataLifecycle.INDIRECT_CASCADE_OWNED,
                exportEntry = "split-group-members.json"
            ),
            PersonalDataTable("split_group_payments", PersonalDataLifecycle.INDIRECT_CASCADE_OWNED, exportEntry = "split-group-payments.json"),
            PersonalDataTable(
                "user_merchant_category_preferences",
                PersonalDataLifecycle.DIRECT_USER_OWNED,
                "user_id",
                "merchant-preferences.json"
            ),
            PersonalDataTable("user_legal_acceptances", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "privacy-activity.json"),
            PersonalDataTable("user_consent_events", PersonalDataLifecycle.DIRECT_USER_OWNED, "user_id", "privacy-activity.json"),
            // The published Terms and Privacy Notice versions, the same for everyone.
            PersonalDataTable("legal_documents", PersonalDataLifecycle.GLOBAL_OR_SHARED),
            // Request counts and errors for the owner's page. Neither says whose they were.
            PersonalDataTable("system_request_counts", PersonalDataLifecycle.GLOBAL_OR_SHARED),
            PersonalDataTable("system_errors", PersonalDataLifecycle.GLOBAL_OR_SHARED),
            PersonalDataTable("categories", PersonalDataLifecycle.GLOBAL_OR_SHARED),
            PersonalDataTable("merchants", PersonalDataLifecycle.GLOBAL_OR_SHARED)
        )
    }
}
