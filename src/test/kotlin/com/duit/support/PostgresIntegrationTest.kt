package com.duit.support

import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

class DuitPostgresContainer(image: DockerImageName) :
    PostgreSQLContainer<DuitPostgresContainer>(image)

@Testcontainers
abstract class PostgresIntegrationTest {
    companion object {
        private val image = DockerImageName
            .parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
            .asCompatibleSubstituteFor("postgres")

        @Container
        @JvmStatic
        val postgres = DuitPostgresContainer(image)
            .withDatabaseName("duit_test")
            .withUsername("duit")
            .withPassword("duit_test")

        @DynamicPropertySource
        @JvmStatic
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.flyway.url") { postgres.jdbcUrl }
            registry.add("spring.flyway.user") { postgres.username }
            registry.add("spring.flyway.password") { postgres.password }
            registry.add("spring.r2dbc.url") {
                postgres.jdbcUrl.replace("jdbc:postgresql:", "r2dbc:postgresql:")
            }
            registry.add("spring.r2dbc.username") { postgres.username }
            registry.add("spring.r2dbc.password") { postgres.password }
        }
    }
}
