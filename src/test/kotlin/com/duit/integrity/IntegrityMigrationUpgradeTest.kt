package com.duit.integrity

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import java.util.UUID

@Tag("database-integration")
@Testcontainers
class IntegrityMigrationUpgradeTest {
    @Test
    fun `representative source data upgrades through the frozen V11 point 2 checkpoint to V30`() {
        flyway("11").migrate()
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(V11_FIXTURE) }
        }

        val checkpoint = flyway("11.2")
        assertEquals(2, checkpoint.migrate().migrationsExecuted)
        checkpoint.validate()
        val frozenHistory = checkpoint.info().applied().associate { it.version.version to it.checksum }
        assertEquals(13, frozenHistory.size)

        assertEquals(14, flyway("26").migrate().migrationsExecuted)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(V26_SPLITS) }
        }
        val candidate = flyway()
        assertEquals(4, candidate.migrate().migrationsExecuted)
        candidate.validate()
        val upgradedHistory = candidate.info().applied().associate { it.version.version to it.checksum }
        assertEquals(frozenHistory, upgradedHistory.filterKeys { it in frozenHistory })
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"
                ).use { rows ->
                    val versions = buildList {
                        while (rows.next()) add(rows.getString(1))
                    }
                    assertEquals((1..11).map(Int::toString) + listOf("11.1", "11.2", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30"), versions)
                }
                statement.executeQuery(
                    """
                    SELECT
                      (SELECT version FROM transactions WHERE id = '$TX_ID') AS tx_version,
                      (SELECT transaction_occurred_at FROM anomaly_alerts WHERE id = '$ALERT_ID') AS alert_time,
                      (SELECT transaction_occurred_at FROM receipt_extractions WHERE id = '$RECEIPT_ID') AS receipt_time,
                      (SELECT transaction_occurred_at FROM statement_rows WHERE id = '$ROW_ID') AS statement_time,
                      (SELECT transaction_occurred_at FROM email_extractions WHERE id = '$EMAIL_ID') AS gmail_time,
                      (SELECT bill_id FROM bill_item_claims WHERE id = '$CLAIM_ID') AS claim_bill
                    """.trimIndent()
                ).use { row ->
                    assertTrue(row.next())
                    assertEquals(0L, row.getLong("tx_version"))
                    assertEquals("2026-01-01T00:00:00Z", row.getTimestamp("alert_time").toInstant().toString())
                    assertEquals("2026-01-01T00:00:00Z", row.getTimestamp("receipt_time").toInstant().toString())
                    assertEquals("2026-01-01T00:00:00Z", row.getTimestamp("statement_time").toInstant().toString())
                    assertEquals("2026-01-01T00:00:00Z", row.getTimestamp("gmail_time").toInstant().toString())
                    assertEquals(BILL_ID, row.getString("claim_bill"))
                }
                statement.executeQuery("SELECT bool_and(approved_at IS NOT NULL AND email_confirmed_at IS NULL) FROM users").use { row ->
                    assertTrue(row.next())
                    assertTrue(row.getBoolean(1), "people who already had an account keep it")
                }
                statement.executeQuery(
                    """
                    SELECT string_agg(p.display_name || ' ' || p.total_owed || ' ' || p.rounding || ' ' || COALESCE(t.amount::text, '-'), ', '
                                      ORDER BY p.participant_token)
                    FROM bill_participants p LEFT JOIN transactions t ON t.id = p.expense_id
                    WHERE p.participant_token LIKE 'v26-%'
                    """.trimIndent()
                ).use { row ->
                    assertTrue(row.next())
                    // Open shares round up and their expense follows; paid, closed and other currencies stay.
                    assertEquals(
                        "Open 12.4500 0.0200 12.4500, Paid 8.0100 0.0000 -, Even 5.0500 0.0000 -, " +
                            "Closed 3.0100 0.0000 -, Dollars 3.0100 0.0000 -",
                        row.getString(1)
                    )
                }
            }
        }
    }

    private fun flyway(target: String? = null): Flyway {
        val configuration = Flyway.configure()
            .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            .locations("classpath:db/migration")
        if (target != null) configuration.target(target)
        return configuration.load()
    }

    companion object {
        private const val USER_ID = "10000000-0000-4000-8000-000000000001"
        private const val TX_ID = "20000000-0000-4000-8000-000000000002"
        private const val ALERT_ID = "30000000-0000-4000-8000-000000000003"
        private const val RECEIPT_ID = "40000000-0000-4000-8000-000000000004"
        private const val ROW_ID = "50000000-0000-4000-8000-000000000005"
        private const val EMAIL_ID = "60000000-0000-4000-8000-000000000006"
        private const val PROFILE_ID = "70000000-0000-4000-8000-000000000007"
        private const val BILL_ID = "80000000-0000-4000-8000-000000000008"
        private const val ITEM_ID = "90000000-0000-4000-8000-000000000009"
        private const val PARTICIPANT_ID = "a0000000-0000-4000-8000-00000000000a"
        private const val CLAIM_ID = "b0000000-0000-4000-8000-00000000000b"
        private const val UPLOAD_ID = "c0000000-0000-4000-8000-00000000000c"

        private const val FRIEND_ID = "10000000-0000-4000-8000-000000000011"
        private const val SHARE_TX_ID = "20000000-0000-4000-8000-000000000012"

        private val V26_SPLITS = """
            INSERT INTO users(id,email,password_hash,full_name) VALUES ('$FRIEND_ID','friend@example.test','hash','Friend');
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at)
            VALUES ('$SHARE_TX_ID','$FRIEND_ID',12.4300,'MYR',12.4300,1.000000,'manual','2026-12-01T00:00:00Z');
            INSERT INTO bills(id,owner_user_id,share_token,currency,subtotal,total_amount,expires_at,status,allocation_version) VALUES
                ('80000000-0000-4000-8000-000000000021','$USER_ID','v26-open','MYR',40.0000,40.0000,'2027-01-01T00:00:00Z','active',3),
                ('80000000-0000-4000-8000-000000000022','$USER_ID','v26-closed','MYR',40.0000,40.0000,'2027-01-01T00:00:00Z','closed',3),
                ('80000000-0000-4000-8000-000000000023','$USER_ID','v26-sgd','SGD',40.0000,40.0000,'2027-01-01T00:00:00Z','active',3);
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed,linked_user_id,expense_id,expense_occurred_at)
            VALUES ('80000000-0000-4000-8000-000000000021','Open','v26-1',12.4300,'$FRIEND_ID','$SHARE_TX_ID','2026-12-01T00:00:00Z');
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed,is_paid,paid_at,paid_amount,paid_allocation_version)
            VALUES ('80000000-0000-4000-8000-000000000021','Paid','v26-2',8.0100,TRUE,NOW(),8.0100,3);
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed) VALUES
                ('80000000-0000-4000-8000-000000000021','Even','v26-3',5.0500),
                ('80000000-0000-4000-8000-000000000022','Closed','v26-4',3.0100),
                ('80000000-0000-4000-8000-000000000023','Dollars','v26-5',3.0100);
        """.trimIndent()

        private val V11_FIXTURE = """
            INSERT INTO users(id,email,password_hash,full_name)
            VALUES ('$USER_ID','upgrade@example.test','hash','Upgrade Fixture');
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at)
            VALUES ('$TX_ID','$USER_ID',10.0000,'MYR',10.0000,1.000000,'manual','2026-01-01T00:00:00Z');
            INSERT INTO anomaly_alerts(id,user_id,transaction_id,anomaly_score,threshold,features,status)
            VALUES ('$ALERT_ID','$USER_ID','$TX_ID',0.8,0.9,'{}','pending');
            INSERT INTO receipt_extractions(id,user_id,transaction_id,raw_ocr_text,extracted_data,confidence,status)
            VALUES ('$RECEIPT_ID','$USER_ID','$TX_ID','','{}','high','confirmed');
            INSERT INTO receipt_items(receipt_extraction_id,transaction_id,name,quantity,unit_price,line_total)
            VALUES ('$RECEIPT_ID','$TX_ID','Item',1.0000,10.0000,10.0000);
            INSERT INTO statement_uploads(id,user_id,file_name,file_hash,status)
            VALUES ('$UPLOAD_ID','$USER_ID','fixture.pdf',repeat('a',64),'confirmed');
            INSERT INTO statement_rows(id,upload_id,row_hash,occurred_at,description,merchant_name,amount,currency,direction,status,transaction_id)
            VALUES ('$ROW_ID','$UPLOAD_ID',repeat('b',64),'2026-01-01T00:00:00Z','Row','Merchant',10.0000,'MYR','debit','imported','$TX_ID');
            INSERT INTO email_extractions(id,user_id,gmail_message_id,sender,subject,received_at,merchant_name,amount,currency,occurred_at,status,transaction_id)
            VALUES ('$EMAIL_ID','$USER_ID','gmail-source','sender','subject','2026-01-01T00:00:00Z','Merchant',10.0000,'MYR','2026-01-01T00:00:00Z','confirmed','$TX_ID');
            INSERT INTO payment_qr_profiles(id,user_id,provider,display_name,qr_payload,is_default)
            VALUES ('$PROFILE_ID','$USER_ID','bank','Profile','payload',true);
            INSERT INTO bills(id,owner_user_id,share_token,currency,subtotal,total_amount,expires_at,payment_qr_profile_id)
            VALUES ('$BILL_ID','$USER_ID','upgrade-bill','MYR',10.0000,10.0000,'2027-01-01T00:00:00Z','$PROFILE_ID');
            INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total)
            VALUES ('$ITEM_ID','$BILL_ID','Item',1.0000,10.0000,10.0000);
            INSERT INTO bill_participants(id,bill_id,display_name,participant_token,total_owed)
            VALUES ('$PARTICIPANT_ID','$BILL_ID','Guest','upgrade-guest',10.0000);
            INSERT INTO bill_item_claims(id,participant_id,bill_item_id,allocated_amount)
            VALUES ('$CLAIM_ID','$PARTICIPANT_ID','$ITEM_ID',10.0000);
        """.trimIndent()

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_integrity_upgrade_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }
    }
}
