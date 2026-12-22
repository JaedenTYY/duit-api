package com.duit.auth

import com.duit.email.AzureEmailClient
import com.duit.email.EmailMessage
import com.duit.provider.ProviderFailure
import com.duit.user.User
import com.duit.user.UserRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.connection.ReactiveRedisConnection
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The reset against a real Redis: links, sessions and access tokens. The database row is a variable. */
@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class PasswordResetIntegrationTest {
    private val encoder = BCryptPasswordEncoder(4)
    private val now = Instant.parse("2026-12-22T04:00:00Z")
    private val userId = UUID.randomUUID()
    private val sent = mutableListOf<EmailMessage>()
    private var row = User(
        id = userId,
        email = "person@example.test",
        passwordHash = requireNotNull(encoder.encode("old password")),
        fullName = "Test Person"
    )
    private val users = mockk<UserRepository>()
    private val email = mockk<AzureEmailClient>()
    private val store = RedisRefreshSessionStore(template, properties, codec)
    private val jwt = jwtAt(now)
    private val service =
        PasswordResetService(users, encoder, template, codec, store, jwt, properties, email, "https://app.example.test/reset-password")

    @BeforeEach
    fun setUp() {
        template.execute { connection: ReactiveRedisConnection -> connection.serverCommands().flushAll() }.then().block()
        coEvery { users.findByEmail(any()) } answers { row.takeIf { it.email == firstArg<String>() } }
        coEvery { users.findById(userId) } answers { row }
        coEvery { users.replacePassword(userId, any(), any()) } answers {
            if (row.passwordHash != secondArg<String>()) 0L
            else 1L.also { row = row.copy(passwordHash = thirdArg()) }
        }
        every { email.enabled } returns true
        every { email.send(any()) } answers { sent += firstArg<EmailMessage>(); Mono.empty() }
    }

    @Test
    fun `a link sets the password once and ends every session and access token`() = runBlocking<Unit> {
        val session = codec.generate()
        store.create(userId, session, Instant.now(), Instant.now().plusSeconds(600), Instant.now().plusSeconds(900)).block()
        val before = jwt.validateAccessToken(jwt.issueAccessToken(userId).token)
        assertThat(jwt.isTokenBlocked(before)).isFalse()

        val token = requestToken(" Person@Example.Test ")
        assertThat(sent.single().to).isEqualTo("person@example.test")
        assertThat(service.reset(token, "new password")).isEqualTo("person@example.test")

        assertThat(encoder.matches("new password", row.passwordHash)).isTrue()
        assertThat(template.hasKey(session.familyKey).block()).isFalse()
        assertThat(jwt.isTokenBlocked(before)).isTrue()
        val later = jwtAt(now.plusSeconds(1))
        assertThat(later.isTokenBlocked(later.validateAccessToken(later.issueAccessToken(userId).token))).isFalse()
        assertThrows<InvalidResetLinkException> { service.reset(token, "another password") }
    }

    @Test
    fun `using one link ends the others`() = runBlocking<Unit> {
        val first = requestToken()
        val second = requestToken()
        service.reset(second, "new password")
        assertThrows<InvalidResetLinkException> { service.reset(first, "another password") }
        assertThat(encoder.matches("new password", row.passwordHash)).isTrue()
    }

    @Test
    fun `a password changed meanwhile wins and nobody is signed out`() = runBlocking<Unit> {
        val session = codec.generate()
        store.create(userId, session, Instant.now(), Instant.now().plusSeconds(600), Instant.now().plusSeconds(900)).block()
        val token = requestToken()
        coEvery { users.replacePassword(any(), any(), any()) } returns 0L
        assertThrows<InvalidResetLinkException> { service.reset(token, "new password") }
        assertThat(template.hasKey(session.familyKey).block()).isTrue()
    }

    @Test
    fun `Redis keeps the link 30 minutes at most and never its code`() = runBlocking<Unit> {
        val token = requestToken()
        val key = template.keys("duit:password-reset:*").collectList().block()!!.single()
        val value = template.opsForValue().get(key).block()!!
        assertThat(key + value).doesNotContain(token, row.passwordHash, row.email)
        assertThat(template.getExpire(key).block()).isBetween(Duration.ofMinutes(29), Duration.ofMinutes(30))
    }

    @Test
    fun `unknown and closed accounts get no email and unknown links fail`() = runBlocking<Unit> {
        service.sendLink("nobody@example.test")
        row = row.copy(isActive = false)
        service.sendLink(row.email)
        assertThat(sent).isEmpty()
        assertThat(template.keys("*").collectList().block()).isEmpty()
        assertThrows<InvalidResetLinkException> { service.reset("unknown", "new password") }
    }

    @Test
    fun `with email off every address gets the same error`() {
        every { email.enabled } returns false
        assertThrows<ProviderFailure> { service.requestLink(row.email) }
        assertThrows<ProviderFailure> { service.requestLink("nobody@example.test") }
    }

    private suspend fun requestToken(address: String = row.email): String {
        service.sendLink(address)
        return sent.last().plainText.substringAfter("https://app.example.test/reset-password#token=").substringBefore('\n')
    }

    companion object {
        @Container
        @JvmStatic
        val redis = GenericContainer(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379)

        private lateinit var factory: LettuceConnectionFactory
        private lateinit var template: ReactiveStringRedisTemplate
        private val properties = RefreshSessionProperties(
            keySecret = "integration-refresh-key-that-is-at-least-thirty-two-bytes",
            retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
            allowedOrigins = listOf("https://app.example.test"),
            redisTimeout = Duration.ofSeconds(2)
        )
        private val codec = RefreshTokenCodec(properties)

        private fun jwtAt(instant: Instant) = JwtService(
            properties = JwtProperties(
                secret = "integration-jwt-secret-that-is-at-least-thirty-two-bytes",
                expirySeconds = 900,
                issuer = "duit-test",
                audience = "duit-test"
            ),
            clock = Clock.fixed(instant, ZoneOffset.UTC),
            redisTemplate = template
        )

        @BeforeAll
        @JvmStatic
        fun connect() {
            factory = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379)).apply { afterPropertiesSet() }
            template = ReactiveStringRedisTemplate(factory)
        }

        @AfterAll
        @JvmStatic
        fun disconnect() = factory.destroy()
    }
}
