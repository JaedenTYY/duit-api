package com.duit.auth

import com.duit.common.RequestCorrelation
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.http.MediaType
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.nio.charset.StandardCharsets
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@AutoConfigureWebTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.flyway.enabled=true",
    ]
)
class AuthRegistrationIntegrationTest {
    @Autowired
    private lateinit var webClient: WebTestClient

    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Autowired
    private lateinit var userRepository: com.duit.user.UserRepository

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @MockkBean
    private lateinit var refreshSessionService: RefreshSessionService

    @org.junit.jupiter.api.BeforeEach
    fun stubRefreshSession() {
        coEvery { refreshSessionService.start(any()) } answers {
            val user = firstArg<com.duit.user.User>()
            RefreshSessionResult(
                auth = AuthResponse(
                    token = "integration-access-token",
                    user = user.toAuthResponse(),
                    expiresAt = java.time.Instant.now().plusSeconds(900)
                ),
                refreshToken = "v1.integration-refresh-token",
                refreshExpiresAt = java.time.Instant.now().plusSeconds(3600)
            )
        }
    }

    @Test
    fun `mixed-case and whitespace duplicate is a controlled conflict with one normalized row`() =
        runBlocking {
            val first = register("Person.Mixed@Example.Test")
            val duplicate = register("  person.mixed@example.test  ")

            assertEquals(201, first.status.value())
            assertControlledConflict(duplicate)
            assertEquals(1L, userCount("person.mixed@example.test"))
        }

    @Test
    fun `concurrent normalized registrations create one user and one controlled conflict`() =
        runBlocking {
            val results = coroutineScope {
                listOf(
                    async(Dispatchers.IO) {
                        register("Concurrent.Person@Example.Test")
                    },
                    async(Dispatchers.IO) {
                        register(" concurrent.person@example.test ")
                    }
                ).awaitAll()
            }

            assertEquals(listOf(201, 409), results.map { it.status.value() }.sorted())
            assertControlledConflict(results.single { it.status.value() == 409 })
            assertEquals(1L, userCount("concurrent.person@example.test"))
        }

    @Test
    fun `a new password replaces only the one it was requested for`() = runBlocking {
        register("reset.person@example.test")
        val user = requireNotNull(userRepository.findByEmail("reset.person@example.test"))
        val id = requireNotNull(user.id)

        assertEquals(1L, userRepository.replacePassword(id, user.passwordHash, "new-hash"))
        assertEquals(0L, userRepository.replacePassword(id, user.passwordHash, "other-hash"))
        assertEquals("new-hash", userRepository.findById(id)?.passwordHash)
    }

    @Test
    fun `unrelated database failure remains internal and does not leak database details`() =
        runBlocking {
            installFailingUserTrigger()
            try {
                val result = register("unrelated.failure@example.test")
                val responseText = responseText(result)

                assertEquals(500, result.status.value())
                assertEquals(
                    "ERR_INTERNAL_500",
                    objectMapper.readTree(responseText).at("/error/code").asText()
                )
                assertEquals(
                    "An unexpected error occurred",
                    objectMapper.readTree(responseText).at("/error/message").asText()
                )
                assertFalse(responseText.contains("SIMULATED_USER_STORAGE_FAILURE"))
                assertFalse(responseText.contains("fail_user_insert"))
                assertFalse(responseText.contains("INSERT INTO"))
                assertEquals(0L, userCount("unrelated.failure@example.test"))
            } finally {
                removeFailingUserTrigger()
            }
        }

    private fun register(email: String): EntityExchangeResult<ByteArray> =
        webClient.post()
            .uri("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "email" to email,
                    "password" to listOf("integration", "test", "value").joinToString("-"),
                    "fullName" to "Integration Test User",
                    "acceptedTermsVersion" to "1.0",
                    "acknowledgedPrivacyVersion" to "1.2"
                )
            )
            .exchange()
            .expectBody()
            .returnResult()

    private fun assertControlledConflict(result: EntityExchangeResult<ByteArray>) {
        val responseText = responseText(result)
        val body = objectMapper.readTree(responseText)

        assertEquals(409, result.status.value())
        assertEquals("ERR_AUTH_002", body.at("/error/code").asText())
        assertEquals("Email already registered", body.at("/error/message").asText())
        assertEquals(
            result.responseHeaders.getFirst(RequestCorrelation.HEADER_NAME),
            body.at("/error/requestId").asText()
        )
        assertFalse(responseText.contains("users_email_key"))
        assertFalse(responseText.contains("23505"))
        assertFalse(responseText.contains("INSERT INTO"))
    }

    private suspend fun userCount(email: String): Long =
        databaseClient.sql("SELECT COUNT(*) AS total FROM users WHERE email = :email")
            .bind("email", email)
            .map { row, _ -> requireNotNull(row.get("total", java.lang.Long::class.java)).toLong() }
            .one()
            .awaitSingle()

    private suspend fun installFailingUserTrigger() {
        databaseClient.sql(
            """
            CREATE OR REPLACE FUNCTION fail_user_insert()
            RETURNS trigger
            LANGUAGE plpgsql
            AS ${'$'}function${'$'}
            BEGIN
                RAISE EXCEPTION 'SIMULATED_USER_STORAGE_FAILURE'
                    USING ERRCODE = '23514';
            END;
            ${'$'}function${'$'}
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            CREATE TRIGGER fail_user_insert_trigger
            BEFORE INSERT ON users
            FOR EACH ROW EXECUTE FUNCTION fail_user_insert()
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun removeFailingUserTrigger() {
        databaseClient.sql(
            "DROP TRIGGER IF EXISTS fail_user_insert_trigger ON users"
        ).fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            "DROP FUNCTION IF EXISTS fail_user_insert()"
        ).fetch().rowsUpdated().awaitSingle()
    }

    private fun responseText(result: EntityExchangeResult<ByteArray>): String {
        val body = String(requireNotNull(result.responseBody), StandardCharsets.UTF_8)
        assertTrue(body.isNotBlank())
        return body
    }

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_auth_registration_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/" +
                    postgres.databaseName
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
