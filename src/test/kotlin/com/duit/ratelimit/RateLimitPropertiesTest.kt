package com.duit.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import java.time.Duration

class RateLimitPropertiesTest {
    @Test
    fun `valid policy accepts bounded positive values`() {
        val properties = enabledProperties(policy())
        assertThat(properties.policy("test").capacity).isEqualTo(5)
    }

    @Test
    fun `enabled limiter requires independent 32 byte secret`() {
        assertThatIllegalArgumentException().isThrownBy {
            RateLimitProperties(enabled = true, keySecret = listOf("too", "short").joinToString("-"))
        }.withMessageContaining("32")
    }

    @Test
    fun `invalid policy values fail configuration construction`() {
        assertThatIllegalArgumentException().isThrownBy {
            enabledProperties(policy(capacity = 0))
        }.withMessageContaining("capacity")
        assertThatIllegalArgumentException().isThrownBy {
            enabledProperties(policy(refillPeriod = Duration.ZERO))
        }.withMessageContaining("refill-period")
        assertThatIllegalArgumentException().isThrownBy {
            enabledProperties(policy(dailyQuota = 0))
        }.withMessageContaining("daily-quota")
        assertThatIllegalArgumentException().isThrownBy {
            enabledProperties(policy(concurrencyLimit = 0))
        }.withMessageContaining("concurrency-limit")
    }

    private fun enabledProperties(policy: RateLimitPolicyProperties) = RateLimitProperties(
        enabled = true,
        keySecret = testRateLimitKey(),
        policies = mapOf("test" to policy)
    )

    private fun policy(
        capacity: Long = 5,
        refillPeriod: Duration = Duration.ofMinutes(1),
        dailyQuota: Long? = 10,
        concurrencyLimit: Int? = 1
    ) = RateLimitPolicyProperties(
        capacity = capacity,
        refillTokens = 5,
        refillPeriod = refillPeriod,
        dailyQuota = dailyQuota,
        concurrencyLimit = concurrencyLimit
    )
}
