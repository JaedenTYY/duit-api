package com.duit.auth

import com.duit.privacy.DeletionMarkerStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.ReactiveRedisConnection

@Tag("redis-integration")
@Testcontainers(disabledWithoutDocker = false)
class RedisRefreshSessionStoreIntegrationTest {
    @BeforeEach
    fun clearRedis() {
        template.execute { connection: ReactiveRedisConnection ->
            connection.serverCommands().flushAll()
        }.then().block()
    }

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
        assertThat(afterReplay.outcome).isEqualTo(RefreshRotationOutcome.INVALID)
        assertThat(template.hasKey(original.familyKey).block()).isFalse()
        assertThat(
            template.opsForZSet().range(codec.userFamilyIndexKey(USER_ID), Range.unbounded()).collectList().block()
        ).isEmpty()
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

    @Test
    fun `family creation atomically indexes the existing family key with configured expiry`() {
        val now = Instant.now()
        val family = createFamily(now)
        val indexKey = codec.userFamilyIndexKey(USER_ID)

        assertThat(template.opsForZSet().range(indexKey, Range.unbounded()).collectList().block())
            .containsExactly(family.familyKey)
        // Compare the stored deadline directly so the client and Redis clocks need no synchronization.
        val expiration = RedisScript.of("return redis.call('PEXPIRETIME', KEYS[1])", Long::class.javaObjectType)
        assertThat(template.execute(expiration, listOf(indexKey)).blockFirst())
            .isEqualTo(now.plus(Duration.ofDays(30)).toEpochMilli())
    }

    @Test
    fun `configured maximum active families rejects creation without unindexing valid families`() {
        val now = Instant.now()
        val families = (1..properties.maxActiveFamilies).map { createFamily(now) }
        val rejected = codec.generate()

        org.assertj.core.api.Assertions.assertThatThrownBy {
            store.create(
                USER_ID,
                rejected,
                now,
                now.plus(Duration.ofDays(7)),
                now.plus(Duration.ofDays(30))
            ).block()
        }.isInstanceOf(RefreshSessionLimitException::class.java)

        assertThat(
            template.opsForZSet().range(codec.userFamilyIndexKey(USER_ID), Range.unbounded()).collectList().block()
        ).containsExactlyInAnyOrderElementsOf(families.map { it.familyKey })
        assertThat(template.hasKey(rejected.familyKey).block()).isFalse()
    }

    @Test
    fun `logout deletes family consumed set and empty user index`() {
        val now = Instant.now()
        val family = createFamily(now)
        val successor = codec.successor(family)
        rotate(family, successor, UUID.randomUUID(), cipher.encrypt(successor.rawToken), now)

        assertThat(store.revoke(successor, "logout").block()).isTrue()
        assertThat(template.hasKey(family.familyKey).block()).isFalse()
        assertThat(template.hasKey(codec.consumedKey(family)).block()).isFalse()
        assertThat(template.hasKey(codec.userFamilyIndexKey(USER_ID)).block()).isFalse()
    }

    @Test
    fun `account revocation verifies marker and deletes all indexed families and consumed sets`() {
        val now = Instant.now()
        val first = createFamily(now)
        val second = createFamily(now)
        val successor = codec.successor(first)
        rotate(first, successor, UUID.randomUUID(), cipher.encrypt(successor.rawToken), now)
        val operationId = UUID.randomUUID()
        template.opsForValue().set(
            codec.deletedUserMarkerKey(USER_ID),
            operationId.toString(),
            Duration.ofDays(30)
        ).block()

        assertThat(store.revokeAccount(USER_ID, operationId).block()).isEqualTo(2)
        assertThat(template.hasKey(first.familyKey).block()).isFalse()
        assertThat(template.hasKey(second.familyKey).block()).isFalse()
        assertThat(template.hasKey(codec.consumedKey(first)).block()).isFalse()
        assertThat(template.hasKey(codec.userFamilyIndexKey(USER_ID)).block()).isFalse()
    }

    @Test
    fun `deletion marker rejects new family creation and preserves another user`() {
        val now = Instant.now()
        val secondUser = UUID.randomUUID()
        val secondFamily = createFamily(now, secondUser)
        template.opsForValue().set(
            codec.deletedUserMarkerKey(USER_ID),
            UUID.randomUUID().toString(),
            Duration.ofDays(30)
        ).block()

        org.assertj.core.api.Assertions.assertThatThrownBy {
            store.create(
                USER_ID,
                codec.generate(),
                now,
                now.plus(Duration.ofDays(7)),
                now.plus(Duration.ofDays(30))
            ).block()
        }.isInstanceOf(DeletedUserSessionException::class.java)

        assertThat(template.hasKey(secondFamily.familyKey).block()).isTrue()
        assertThat(
            template.opsForZSet().range(codec.userFamilyIndexKey(secondUser), Range.unbounded()).collectList().block()
        ).containsExactly(secondFamily.familyKey)
    }

    @Test
    fun `deletion marker uses the refresh bound and is removed only by its operation`() {
        val operationId = UUID.randomUUID()
        val otherOperationId = UUID.randomUUID()

        assertThat(markerStore.create(USER_ID, operationId).block()).isTrue()
        assertThat(markerStore.create(USER_ID, otherOperationId).block()).isFalse()
        assertThat(template.getExpire(codec.deletedUserMarkerKey(USER_ID)).block())
            .isGreaterThan(Duration.ofDays(29))
            .isLessThanOrEqualTo(Duration.ofDays(30))
        assertThat(markerStore.removeIfOwned(USER_ID, otherOperationId).block()).isFalse()
        assertThat(markerStore.isMarked(USER_ID).block()).isTrue()
        assertThat(markerStore.removeIfOwned(USER_ID, operationId).block()).isTrue()
        assertThat(markerStore.isMarked(USER_ID).block()).isFalse()
    }

    @Test
    fun `old unindexed family stays bounded and can be removed by user-unavailable cleanup`() {
        val now = Instant.now()
        val oldFamily = codec.generate()
        val successor = codec.successor(oldFamily)
        val absolute = now.plus(Duration.ofMinutes(5))
        template.opsForHash<String, String>().putAll(
            oldFamily.familyKey,
            mapOf(
                "user_id" to USER_ID.toString(),
                "current_digest" to oldFamily.tokenDigest,
                "issued_at_ms" to now.toEpochMilli().toString(),
                "last_used_ms" to now.toEpochMilli().toString(),
                "idle_expires_at_ms" to absolute.toEpochMilli().toString(),
                "absolute_expires_at_ms" to absolute.toEpochMilli().toString(),
                "rotation" to "0",
                "revoked" to "0"
            )
        ).block()
        template.expireAt(oldFamily.familyKey, absolute).block()
        val operationId = UUID.randomUUID()
        template.opsForValue().set(
            codec.deletedUserMarkerKey(USER_ID),
            operationId.toString(),
            Duration.ofMinutes(5)
        ).block()

        assertThat(store.revokeAccount(USER_ID, operationId).block()).isZero()
        assertThat(template.hasKey(oldFamily.familyKey).block()).isTrue()

        val rotation = rotate(
            oldFamily,
            successor,
            UUID.randomUUID(),
            cipher.encrypt(successor.rawToken),
            now.plusMillis(1)
        )
        assertThat(rotation.outcome).isEqualTo(RefreshRotationOutcome.ROTATED)
        assertThat(store.revoke(successor, "user-unavailable").block()).isTrue()
        assertThat(template.hasKey(oldFamily.familyKey).block()).isFalse()
        assertThat(template.hasKey(codec.consumedKey(oldFamily)).block()).isFalse()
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
        private lateinit var markerStore: DeletionMarkerStore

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
            markerStore = DeletionMarkerStore(
                template,
                codec,
                properties,
                JwtProperties(
                    secret = "integration-jwt-secret-that-is-at-least-thirty-two-bytes",
                    expirySeconds = 900,
                    issuer = "duit-test",
                    audience = "duit-test"
                )
            )
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            factory.destroy()
        }
    }
}
