package com.duit.transaction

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
import java.time.Instant
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true", "app.mock-ai=true"])
class TransactionListDatabaseIntegrationTest {
    @Autowired private lateinit var db: DatabaseClient
    @Autowired private lateinit var service: TransactionService
    @Autowired private lateinit var assembler: TransactionResponseAssembler
    @Autowired private lateinit var repository: TransactionRepository

    @BeforeEach
    fun seed() = runBlocking {
        db.sql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements").fetch().rowsUpdated().awaitSingle()
        db.sql("TRUNCATE users, categories, merchants CASCADE").fetch().rowsUpdated().awaitSingle()
        db.sql("""
            INSERT INTO users(id,email,password_hash,full_name) VALUES
              ('$OWNER','owner@test.invalid','unused','Owner'),
              ('$OTHER','other@test.invalid','unused','Other');
            INSERT INTO categories(id,name,icon,color) VALUES
              ('$CATEGORY','Food',NULL,'#2563eb');
            INSERT INTO merchants(id,name,canonical) VALUES
              ('$MERCHANT','Shared merchant','shared merchant');
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,merchant_id,category_id,source,occurred_at)
            SELECT ('30000000-0000-0000-0000-' || lpad(i::text,12,'0'))::uuid,
              '$OWNER'::uuid,12.3400,'MYR',12.3400,1.000000,
              CASE WHEN i%7=0 THEN NULL ELSE '$MERCHANT'::uuid END,
              CASE WHEN i%10=0 THEN NULL ELSE '$CATEGORY'::uuid END,
              'manual','2026-09-28T04:00:00Z'::timestamptz
            FROM generate_series(1,120) i;
            INSERT INTO transactions(id,user_id,amount,amount_myr,source,occurred_at) VALUES
              ('30000000-0000-0000-0000-000000000121','$OWNER',1,1,'manual','2026-09-27T04:00:00Z'),
              ('30000000-0000-0000-0000-000000000999','$OTHER',99,99,'manual','2026-09-28T04:00:00Z');
        """.trimIndent()).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `actual SQL count stays three for twenty and one hundred rows`() = runBlocking {
        for (limit in listOf(20, 100)) {
            val before = relevantQueryCount()
            val page = service.getTransactions(OWNER, limit, null, null)
            val calls = relevantQueryCount() - before
            assertThat(page.transactions).hasSize(limit)
            assertThat(calls).describedAs("SQL statements for page size %s", limit).isEqualTo(3L)
        }
    }

    @Test
    fun `batch response equals single response with repeated references nulls and exact money`() = runBlocking {
        val page = service.getTransactions(OWNER, 100, null, null)
        for (response in page.transactions) {
            val transaction = requireNotNull(repository.findByIdAndUserId(response.id, OWNER))
            assertThat(response).isEqualTo(assembler.toResponse(transaction))
            assertThat(response.amount).isEqualTo("12.3400")
            assertThat(response.amountMyr).isEqualTo("12.3400")
            assertThat(response.fxRate).isEqualTo("1.000000")
        }
        assertThat(page.transactions.any { it.categoryId == null && it.categoryName == null }).isTrue()
        assertThat(page.transactions.any { it.merchantId == null && it.merchantName == null }).isTrue()
        Unit
    }

    @Test
    fun `cursor traverses equal timestamps without duplication and isolates accounts`() = runBlocking {
        val seen = mutableListOf<TransactionResponse>()
        var cursor: Instant? = null
        var cursorId: UUID? = null
        do {
            val page = service.getTransactions(OWNER, 17, cursor, cursorId)
            seen += page.transactions
            cursor = page.nextCursor?.let(Instant::parse)
            cursorId = page.nextCursorId?.let(UUID::fromString)
        } while (page.hasMore)
        val expected = (120 downTo 1).map { UUID.fromString("30000000-0000-0000-0000-" + it.toString().padStart(12, '0')) } +
            UUID.fromString("30000000-0000-0000-0000-000000000121")
        assertThat(seen.map { it.id }).containsExactlyElementsOf(expected)
        assertThat(seen.map { it.userId }.toSet()).containsExactly(OWNER)
        val other = service.getTransactions(OTHER, 100, null, null)
        assertThat(other.transactions.map { it.id }).containsExactly(UUID.fromString("30000000-0000-0000-0000-000000000999"))
        assertThat(other.hasMore).isFalse()
        Unit
    }

    @Test
    fun `null only and empty pages skip both enrichment queries`() = runBlocking {
        val before = relevantQueryCount()
        val page = service.getTransactions(OWNER, 20, Instant.parse("2026-09-28T04:00:00Z"), UUID.fromString("30000000-0000-0000-0000-000000000001"))
        assertThat(relevantQueryCount() - before).isEqualTo(1L)
        assertThat(page.transactions).hasSize(1)
        assertThat(page.transactions.single().categoryName).isNull()
        assertThat(page.transactions.single().merchantName).isNull()
        assertThat(page.hasMore).isFalse()
        val emptyBefore = relevantQueryCount()
        val empty = service.getTransactions(OWNER, 20, Instant.parse(requireNotNull(page.nextCursor)), page.nextCursorId?.let(UUID::fromString))
        assertThat(relevantQueryCount() - emptyBefore).isEqualTo(1L)
        assertThat(empty.transactions).isEmpty()
        assertThat(empty.nextCursor).isNull()
        assertThat(empty.nextCursorId).isNull()
        assertThat(empty.hasMore).isFalse()
        Unit
    }

    private suspend fun relevantQueryCount(): Long = db.sql("""
        SELECT COALESCE(SUM(calls),0)::bigint AS calls FROM pg_stat_statements
        WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
          AND query NOT ILIKE '%pg_stat_statements%'
          AND query ILIKE 'SELECT%'
          AND (query ILIKE '%transactions%' OR query ILIKE '%categories%' OR query ILIKE '%merchants%')
    """.trimIndent()).map { row, _ -> requireNotNull(row.get("calls", java.lang.Long::class.java)).toLong() }.one().awaitSingle()

    companion object {
        private val OWNER = UUID.fromString("10000000-0000-0000-0000-000000000001")
        private val OTHER = UUID.fromString("10000000-0000-0000-0000-000000000002")
        private val CATEGORY = UUID.fromString("20000000-0000-0000-0000-000000000001")
        private val MERCHANT = UUID.fromString("40000000-0000-0000-0000-000000000001")
        @Container @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4").asCompatibleSubstituteFor("postgres")).apply {
            withDatabaseName("duit_list_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
            withCommand("postgres", "-c", "shared_preload_libraries=timescaledb,pg_stat_statements")
        }
        @JvmStatic @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") { "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/${postgres.databaseName}" }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
