package com.duit.auth

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class RedisRefreshSessionStoreIntegrationTest {
    @Test
    fun `normal rotation and duplicate retry return one successor`() {
        val now = Instant.now()
        val original = createFamily(now)
        val successor = codec.successor(original)
        val requestId = UUID.randomUUID()
        val encrypted = cipher.encrypt(successor.rawToken)

        val rotated = rotate(original, successor, requestId, encrypted, now)
        val duplicate = rotate(original, codec.successor(original), requestId, "unused", now.plusMillis(1))

        assertThat(rotated.outcome).isEqualTo(RefreshRotationOutcome.ROTATED)
        assertThat(duplicate.outcome).isEqualTo(RefreshRotationOutcome.DUPLICATE)
        assertThat(cipher.decrypt(requireNotNull(duplicate.encryptedSuccessor)))
            .isEqualTo(successor.rawToken)
    }

    @Test
    fun `concurrent same request ID creates exactly one active successor across instances`() {
        val now = Instant.now()
        val original = createFamily(now)
        val requestId = UUID.randomUUID()
        val first = codec.successor(original)
        val second = codec.successor(original)

        val results = Flux.merge(
            store.rotate(
                original, requestId, first, cipher.encrypt(first.rawToken),
                now, now.plus(Duration.ofDays(7))
            ),
            secondStore.rotate(
                original, requestId, second, cipher.encrypt(second.rawToken),
                now, now.plus(Duration.ofDays(7))
            )
        ).collectList().block()!!

        assertThat(results.map { it.outcome })
            .containsExactlyInAnyOrder(
                RefreshRotationOutcome.ROTATED,
                RefreshRotationOutcome.DUPLICATE
            )
        val activeRaw = results.mapNotNull { it.encryptedSuccessor }
            .map(cipher::decrypt)
            .distinct()
            .single()
        val active = requireNotNull(codec.material(activeRaw))
        val next = codec.successor(active)
        assertThat(
            rotate(active, next, UUID.randomUUID(), cipher.encrypt(next.rawToken), now.plusMillis(2)).outcome
        ).isEqualTo(RefreshRotationOutcome.ROTATED)
    }

    @Test
    fun `old token replay revokes the complete family`() {
        val now = Instant.now()
        val original = createFamily(now)
        val successor = codec.successor(original)
        rotate(original, successor, UUID.randomUUID(), cipher.encrypt(successor.rawToken), now)
        val replaySuccessor = codec.successor(original)
        val postReplaySuccessor = codec.successor(successor)

        val replay = rotate(
            original,
            replaySuccessor,
            UUID.randomUUID(),
            cipher.encrypt(replaySuccessor.rawToken),
            now.plusMillis(1)
        )
        val afterReplay = rotate(
            successor,
            postReplaySuccessor,
            UUID.randomUUID(),
            cipher.encrypt(postReplaySuccessor.rawToken),
            now.plusMillis(2)
        )

        assertThat(replay.outcome).isEqualTo(RefreshRotationOutcome.REPLAY)
        assertThat(afterReplay.outcome).isEqualTo(RefreshRotationOutcome.REVOKED)
    }

    @Test
    fun `idle and absolute expiry reject rotation and keys expire`() {
        val now = Instant.now()
        val idleExpired = codec.generate()
        assertThat(
            store.create(
                USER_ID,
                idleExpired,
                now.minusSeconds(10),
                now.minusMillis(1),
                now.plusSeconds(5)
            ).block()
        ).isTrue()
        val idleResult = rotate(
            idleExpired,
            codec.successor(idleExpired),
            UUID.randomUUID(),
            cipher.encrypt(codec.successor(idleExpired).rawToken),
            now
        )
        assertThat(idleResult.outcome).isEqualTo(RefreshRotationOutcome.EXPIRED)

        val absoluteExpired = codec.generate()
        assertThat(
            store.create(
                USER_ID,
                absoluteExpired,
                now,
                now.plusSeconds(30),
                now.plusSeconds(5)
            ).block()
        ).isTrue()
        val absoluteSuccessor = codec.successor(absoluteExpired)
        val absoluteResult = rotate(
            absoluteExpired,
            absoluteSuccessor,
            UUID.randomUUID(),
            cipher.encrypt(absoluteSuccessor.rawToken),
            now.plusSeconds(6)
        )
        assertThat(absoluteResult.outcome).isEqualTo(RefreshRotationOutcome.EXPIRED)

        val shortLived = codec.generate()
        assertThat(
            store.create(
                USER_ID,
                shortLived,
                now,
                now.plusMillis(250),
                now.plusMillis(250)
            ).block()
        ).isTrue()
        Mono.delay(Duration.ofMillis(350)).block()
        assertThat(template.hasKey(shortLived.familyKey).block()).isFalse()
    }

    @Test
    fun `families remain isolated between users`() {
        val now = Instant.now()
        val first = createFamily(now, USER_ID)
        val secondUser = UUID.randomUUID()
        val second = createFamily(now, secondUser)
        val firstResult = rotate(
            first,
            codec.successor(first),
            UUID.randomUUID(),
            cipher.encrypt(codec.successor(first).rawToken),
            now
        )
        val secondResult = rotate(
            second,
            codec.successor(second),
            UUID.randomUUID(),
            cipher.encrypt(codec.successor(second).rawToken),
            now
        )

        assertThat(firstResult.userId).isEqualTo(USER_ID)
        assertThat(secondResult.userId).isEqualTo(secondUser)
        assertThat(first.familyKey).isNotEqualTo(second.familyKey)
    }

    private fun createFamily(
        now: Instant,
        userId: UUID = USER_ID
    ): RefreshTokenMaterial =
        codec.generate().also {
            assertThat(
                store.create(
                    userId,
                    it,
                    now,
                    now.plus(Duration.ofDays(7)),
                    now.plus(Duration.ofDays(30))
                ).block()
            ).isTrue()
        }

    private fun rotate(
        current: RefreshTokenMaterial,
        successor: RefreshTokenMaterial,
        requestId: UUID,
        encrypted: String,
        now: Instant
    ): RefreshRotationResult =
        store.rotate(
            current,
            requestId,
            successor,
            encrypted,
            now,
            now.plus(Duration.ofDays(7))
        ).block()!!

    companion object {
        private val USER_ID = UUID.fromString("d6031b84-f6be-49af-92eb-29a501c2777e")

        @Container
        @JvmStatic
        val redis = GenericContainer(DockerImageName.parse("redis:7.2-alpine"))
            .withExposedPorts(6379)

        private lateinit var factory: LettuceConnectionFactory
        private lateinit var template: ReactiveStringRedisTemplate
        private lateinit var properties: RefreshSessionProperties
        private lateinit var codec: RefreshTokenCodec
        private lateinit var cipher: RefreshRetryCipher
        private lateinit var store: RedisRefreshSessionStore
        private lateinit var secondStore: RedisRefreshSessionStore

        @BeforeAll
        @JvmStatic
        fun setUp() {
            factory = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379))
            factory.afterPropertiesSet()
            template = ReactiveStringRedisTemplate(factory)
            properties = RefreshSessionProperties(
                keySecret = "integration-refresh-key-that-is-at-least-thirty-two-bytes",
                retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
                allowedOrigins = listOf("https://app.example.test"),
                redisTimeout = Duration.ofSeconds(2)
            )
            codec = RefreshTokenCodec(properties)
            cipher = RefreshRetryCipher(properties)
            store = RedisRefreshSessionStore(template, properties, codec)
            secondStore = RedisRefreshSessionStore(template, properties, codec)
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            factory.destroy()
        }
    }
}
