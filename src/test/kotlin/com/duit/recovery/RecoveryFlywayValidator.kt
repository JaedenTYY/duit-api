package com.duit.recovery

import org.flywaydb.core.Flyway
import java.sql.DriverManager
import kotlin.system.exitProcess

private const val EXIT_CONFIGURATION = 10
private const val EXIT_VALIDATION = 43

fun main() {
    val jdbcUrl = System.getenv("RECOVERY_JDBC_URL")
    val username = System.getenv("RECOVERY_JDBC_USER")
    val password = System.getenv("RECOVERY_JDBC_PASSWORD")
    val expectedDatabase = System.getenv("RECOVERY_EXPECTED_DATABASE")
    val expectedClusterFingerprint = System.getenv("RECOVERY_EXPECTED_CLUSTER_FINGERPRINT")
    val expectedServerMajor = System.getenv("RECOVERY_EXPECTED_SERVER_MAJOR")
    val expectedFlywayHistory = System.getenv("RECOVERY_EXPECTED_FLYWAY_HISTORY")

    if (listOf(
            jdbcUrl,
            username,
            password,
            expectedDatabase,
            expectedClusterFingerprint,
            expectedServerMajor,
            expectedFlywayHistory,
        ).any { it.isNullOrBlank() }
    ) {
        println("{\"schema_version\":1,\"stage\":\"flyway_validation\",\"status\":\"failed\",\"category\":\"configuration\",\"exit_code\":10}")
        exitProcess(EXIT_CONFIGURATION)
    }

    val targetMatches = try {
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            val identity = connection.createStatement().use { statement ->
                statement.executeQuery(
                    """
                    SELECT current_database(),
                           (SELECT system_identifier::text FROM pg_control_system()),
                           (current_setting('server_version_num')::integer / 10000)::text
                    """.trimIndent(),
                ).use { result ->
                    check(result.next())
                    Triple(result.getString(1), result.getString(2), result.getString(3))
                }
            }
            val flywayHistory = connection.createStatement().use { statement ->
                statement.executeQuery(
                    """
                    SELECT string_agg(version || ':' || COALESCE(checksum::text, 'null'), ',' ORDER BY installed_rank)
                    FROM flyway_schema_history
                    WHERE success
                    """.trimIndent(),
                ).use { result ->
                    check(result.next())
                    result.getString(1)
                }
            }
            identity.first == expectedDatabase &&
                identity.second == expectedClusterFingerprint &&
                identity.third == expectedServerMajor &&
                flywayHistory == expectedFlywayHistory
        }
    } catch (_: Exception) {
        println("{\"schema_version\":1,\"stage\":\"target_validation\",\"status\":\"failed\",\"category\":\"infrastructure\",\"exit_code\":43}")
        exitProcess(EXIT_VALIDATION)
    }

    if (!targetMatches) {
        println("{\"schema_version\":1,\"stage\":\"target_validation\",\"status\":\"failed\",\"category\":\"safety\",\"exit_code\":43}")
        exitProcess(EXIT_VALIDATION)
    }

    val result = try {
        Flyway.configure()
            .dataSource(jdbcUrl, username, password)
            .locations("classpath:db/migration")
            .cleanDisabled(true)
            .load()
            .validateWithResult()
    } catch (_: Exception) {
        println("{\"schema_version\":1,\"stage\":\"flyway_validation\",\"status\":\"failed\",\"category\":\"infrastructure\",\"exit_code\":43}")
        exitProcess(EXIT_VALIDATION)
    }

    if (!result.validationSuccessful || result.invalidMigrations.isNotEmpty()) {
        println("{\"schema_version\":1,\"stage\":\"flyway_validation\",\"status\":\"failed\",\"category\":\"compatibility\",\"exit_code\":43}")
        exitProcess(EXIT_VALIDATION)
    }

    println("{\"schema_version\":1,\"stage\":\"flyway_validation\",\"status\":\"passed\",\"category\":\"none\",\"exit_code\":0}")
}
