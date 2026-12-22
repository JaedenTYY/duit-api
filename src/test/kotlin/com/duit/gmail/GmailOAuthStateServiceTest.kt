package com.duit.gmail

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Duration
import java.util.UUID

class GmailOAuthStateServiceTest {
    private val values = mockk<ReactiveValueOperations<String, String>>()
    private val redis = mockk<ReactiveStringRedisTemplate> { every { opsForValue() } returns values }
    private val states = GmailOAuthStateService(redis)
    private val user = UUID.fromString("00000000-0000-0000-0000-000000000001")

    @Test
    fun `a new state is long, random and expires in ten minutes`() {
        every { values.set(any(), user.toString(), Duration.ofMinutes(10)) } returns Mono.just(true)

        val first = states.create(user).block()!!
        val second = states.create(user).block()!!

        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertTrue(first != second)
        verify { values.set("gmail:oauth-state:$first", user.toString(), Duration.ofMinutes(10)) }
    }

    @Test
    fun `a state Redis did not store is never handed out`() {
        every { values.set(any(), any(), any<Duration>()) } returns Mono.just(false)

        StepVerifier.create(states.create(user)).expectError(GmailConnectionException::class.java).verify()
    }

    @Test
    fun `a state is read and deleted in one step so it works only once`() {
        every { values.getAndDelete("gmail:oauth-state:abc") } returnsMany listOf(Mono.just(user.toString()), Mono.empty())

        StepVerifier.create(states.consume("abc")).expectNext(user).verifyComplete()
        StepVerifier.create(states.consume("abc")).expectError(GmailConnectionException::class.java).verify()
        verify(exactly = 0) { values.get(any()) }
    }

    @Test
    fun `an unknown, expired or corrupted state is refused`() {
        every { values.getAndDelete("gmail:oauth-state:gone") } returns Mono.empty()
        every { values.getAndDelete("gmail:oauth-state:bad") } returns Mono.just("not-a-user-id")

        StepVerifier.create(states.consume("gone")).expectError(GmailConnectionException::class.java).verify()
        StepVerifier.create(states.consume("bad")).expectError(GmailConnectionException::class.java).verify()
    }
}
