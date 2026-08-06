package com.duit.recovery

import org.flywaydb.core.Flyway
import kotlin.system.exitProcess

private const val EXIT_CONFIGURATION = 10
private const val EXIT_VALIDATION = 43

fun main() {
    val jdbcUrl = System.getenv("RECOVERY_JDBC_URL")
    val username = System.getenv("RECOVERY_JDBC_USER")
    val password = System.getenv("RECOVERY_JDBC_PASSWORD")

    if (jdbcUrl.isNullOrBlank() || username.isNullOrBlank() || password.isNullOrBlank()) {
        println("{\"schema_version\":1,\"stage\":\"flyway_validation\",\"status\":\"failed\",\"category\":\"configuration\",\"exit_code\":10}")
        exitProcess(EXIT_CONFIGURATION)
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
