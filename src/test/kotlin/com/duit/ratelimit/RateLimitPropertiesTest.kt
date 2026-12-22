package com.duit.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.assertj.core.api.Assertions.assertThatThrownBy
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

    @Test
    fun `enabled startup rejects a missing required built in policy`() {
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey(),
            policies = mapOf("custom" to policy())
        )

        val startupValidator =
            RateLimitConfiguration().rateLimitPolicyConfigurationValidator(properties)

        assertThatThrownBy(startupValidator::afterSingletonsInstantiated)
            .isInstanceOf(RateLimitConfigurationException::class.java)
            .hasMessageContaining(RateLimitPolicyNames.GUEST_READ_IP)
    }

    @Test
    fun `all required policies satisfy startup validation`() {
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey(),
            policies = RateLimitPolicyNames.REQUIRED_BUILT_INS.associateWith {
                policy(identityStrategy = strategyFor(it))
            }
        )

        RateLimitConfiguration()
            .rateLimitPolicyConfigurationValidator(properties)
            .afterSingletonsInstantiated()
    }

    @Test
    fun `identity strategy rejects an incompatible subject without exposing its value`() {
        val rawIdentity = "private-user-value"
        val properties = RateLimitProperties(
            enabled = true,
            keySecret = testRateLimitKey(),
            policies = mapOf(
                "ip-only" to policy(identityStrategy = RateLimitIdentityStrategy.IP)
            )
        )

        assertThatThrownBy {
            properties.validateSubject(
                "ip-only",
                RateLimitSubject(RateLimitSubjectTypes.USER, rawIdentity)
            )
        }
            .isInstanceOf(RateLimitConfigurationException::class.java)
            .hasMessageNotContaining(rawIdentity)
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
        concurrencyLimit: Int? = 1,
        identityStrategy: RateLimitIdentityStrategy = RateLimitIdentityStrategy.USER
    ) = RateLimitPolicyProperties(
        capacity = capacity,
        refillTokens = 5,
        refillPeriod = refillPeriod,
        dailyQuota = dailyQuota,
        concurrencyLimit = concurrencyLimit,
        identityStrategy = identityStrategy
    )

    private fun strategyFor(policyName: String): RateLimitIdentityStrategy = when (policyName) {
        RateLimitPolicyNames.LOGIN_IP,
        RateLimitPolicyNames.REGISTER_IP,
        RateLimitPolicyNames.PASSWORD_RESET_IP,
        RateLimitPolicyNames.GUEST_READ_IP,
        RateLimitPolicyNames.GUEST_WRITE_IP -> RateLimitIdentityStrategy.IP
        RateLimitPolicyNames.LOGIN_IDENTITY,
        RateLimitPolicyNames.REGISTER_IDENTITY -> RateLimitIdentityStrategy.EMAIL_AND_IP
        RateLimitPolicyNames.PASSWORD_RESET_EMAIL -> RateLimitIdentityStrategy.EMAIL
        RateLimitPolicyNames.GUEST_READ_TOKEN_IP,
        RateLimitPolicyNames.GUEST_WRITE_TOKEN_IP -> RateLimitIdentityStrategy.GUEST_TOKEN_AND_IP
        else -> RateLimitIdentityStrategy.USER
    }
}
