package com.duit.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RateLimitIdentityHasherTest {
    private val properties = RateLimitProperties(
        enabled = true,
        keySecret = testRateLimitKey()
    )

    @Test
    fun `same secret policy and identity produce stable key`() {
        val first = RateLimitIdentityHasher(properties)
            .redisIdentity("login", RateLimitSubject("email", "person@example.test"))
        val second = RateLimitIdentityHasher(properties)
            .redisIdentity("login", RateLimitSubject("email", "person@example.test"))
        assertThat(first).isEqualTo(second)
    }

    @Test
    fun `policy separation and secret rotation change identities`() {
        val hasher = RateLimitIdentityHasher(properties)
        val subject = RateLimitSubject("user", "74d6c6ab-6f64-4af5-8e66-50d592436fc5")
        assertThat(hasher.redisIdentity("receipt", subject))
            .isNotEqualTo(hasher.redisIdentity("statement", subject))

        val rotated = RateLimitIdentityHasher(
            properties.copy(keySecret = testRateLimitKey("rotated"))
        )
        assertThat(rotated.redisIdentity("receipt", subject))
            .isNotEqualTo(hasher.redisIdentity("receipt", subject))
    }

    @Test
    fun `derived key contains no raw private identity`() {
        val email = "person@example.test"
        val ip = "2001:db8::1"
        val key = RateLimitIdentityHasher(properties)
            .redisIdentity("login", RateLimitSubject("email-and-ip", "$email|$ip"))
        assertThat(key).doesNotContain(email, ip, "@", ":")
        assertThat(key.length).isLessThanOrEqualTo(64)
    }
}
