package com.duit.auth

import com.duit.email.AzureEmailClient
import com.duit.email.EmailMessage
import com.duit.user.User
import com.duit.user.UserRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Confirmation links against a real Redis. The database row is a variable; the queries run in PrivacyControlsIntegrationTest. */
@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class AccountAccessIntegrationTest {
    private val userId = UUID.randomUUID()
    private var row = User(id = userId, email = "mei@example.test", passwordHash = "hash", fullName = "Mei <b>Ling</b>")
    private val users = mockk<UserRepository>()
    private val email = mockk<AzureEmailClient>()

    @BeforeEach
    fun setUp() {
        template.execute { connection: ReactiveRedisConnection -> connection.serverCommands().flushAll() }.then().block()
        coEvery { users.findByEmail(any()) } answers { row.takeIf { it.email == firstArg<String>() } }
        coEvery { users.findById(userId) } answers { row }
        coEvery { users.confirmEmail(userId, any()) } answers {
            if (row.emailConfirmedAt != null) 0L
            else 1L.also { row = row.copy(emailConfirmedAt = Instant.now(), approvedAt = if (secondArg()) Instant.now() else null) }
        }
        every { email.enabled } returns true
        every { email.send(any()) } returns Mono.empty()
    }

    @Test
    fun `a link confirms the address, can be opened again, and tells the approver once`() = runBlocking<Unit> {
        val access = access()
        val token = link(access, " Mei@Example.Test ")
        assertThat(access.confirm(token)).isTrue()
        assertThat(access.confirm(token)).isTrue()
        assertThat(row.emailConfirmedAt).isNotNull()
        val notices = mutableListOf<EmailMessage>()
        verify(timeout = 2000, exactly = 1) { email.send(match { it.to == "boss@example.test" && notices.add(it) }) }
        assertThat(notices.first().html).contains("https://app.example.test/admin").doesNotContain("<b>Ling")
    }

    @Test
    fun `an open Duit lets the person in as soon as the address is confirmed`() = runBlocking<Unit> {
        val access = access(inviteOnly = false)
        assertThat(access.confirm(link(access))).isFalse()
        assertThat(row.approvedAt).isNotNull()
    }

    @Test
    fun `Redis keeps the link a day at most and never its code or the address`() = runBlocking<Unit> {
        val token = link(access())
        val key = template.keys("duit:email-confirmation:*").collectList().block()!!.single()
        assertThat(key + template.opsForValue().get(key).block()).doesNotContain(token, row.email)
        assertThat(template.getExpire(key).block()).isBetween(Duration.ofHours(23), Duration.ofHours(24))
    }

    @Test
    fun `unknown links fail and nothing is sent to unknown or confirmed addresses`() = runBlocking<Unit> {
        val access = access()
        assertThrows<InvalidConfirmationLinkException> { access.confirm("unknown") }
        access.sendLink("nobody@example.test")
        row = row.copy(emailConfirmedAt = Instant.now())
        access.sendLink(row.email)
        verify(exactly = 0) { email.send(any()) }
    }

    private fun access(inviteOnly: Boolean = true) = AccountAccessService(
        users, template, codec, properties, email, BetaAccess(inviteOnly, " Boss@Example.Test ,"), "https://app.example.test/reset-password"
    )

    private suspend fun link(access: AccountAccessService, address: String = row.email): String {
        val sent = mutableListOf<EmailMessage>()
        every { email.send(any()) } answers { sent += firstArg<EmailMessage>(); Mono.empty() }
        access.sendLink(address)
        return sent.single().plainText.substringAfter("https://app.example.test/confirm-email#token=").substringBefore('\n')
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
