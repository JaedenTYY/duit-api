package com.duit.ratelimit

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

@Validated
@ConfigurationProperties(prefix = "app.rate-limit")
data class RateLimitProperties(
    val enabled: Boolean = false,
    val keySecret: String = "",
    val trustedProxies: List<String> = emptyList(),
    val redisTimeout: Duration = Duration.ofMillis(500),
    val policies: Map<String, RateLimitPolicyProperties> = emptyMap()
) {
    init {
        require(!enabled || keySecret.toByteArray(Charsets.UTF_8).size >= MINIMUM_KEY_BYTES) {
            "app.rate-limit.key-secret must contain at least $MINIMUM_KEY_BYTES UTF-8 bytes when rate limiting is enabled"
        }
        require(redisTimeout > Duration.ZERO && redisTimeout <= MAXIMUM_REDIS_TIMEOUT) {
            "app.rate-limit.redis-timeout must be positive and no greater than $MAXIMUM_REDIS_TIMEOUT"
        }
        val normalizedNames = policies.keys.map { it.lowercase() }
        require(normalizedNames.distinct().size == normalizedNames.size) {
            "app.rate-limit policy names must be unique ignoring case"
        }
        policies.forEach { (name, policy) -> policy.validate(name) }
    }

    fun policy(name: String): RateLimitPolicyProperties =
        policies[name] ?: throw RateLimitConfigurationException(
            "Required rate-limit policy is not configured"
        )

    fun validateRequiredPolicies() {
        if (!enabled) return
        val missing = RateLimitPolicyNames.REQUIRED_BUILT_INS - policies.keys
        if (missing.isNotEmpty()) {
            throw RateLimitConfigurationException(
                "Missing required rate-limit policies: ${missing.sorted().joinToString(", ")}"
            )
        }
    }

    fun validateSubject(policyName: String, subject: RateLimitSubject) {
        val policy = policy(policyName)
        if (subject.type !in policy.identityStrategy.permittedSubjectTypes) {
            throw RateLimitConfigurationException(
                "Rate-limit policy '$policyName' received an incompatible identity type"
            )
        }
    }

    companion object {
        const val MINIMUM_KEY_BYTES = 32
        private val MAXIMUM_REDIS_TIMEOUT = Duration.ofSeconds(5)
    }
}

data class RateLimitPolicyProperties(
    val capacity: Long,
    val refillTokens: Long,
    val refillPeriod: Duration,
    val dailyQuota: Long? = null,
    val concurrencyLimit: Int? = null,
    val globalConcurrencyLimit: Int? = null,
    val concurrencyLeaseDuration: Duration = Duration.ofMinutes(2),
    val failureMode: RateLimitFailureMode = RateLimitFailureMode.FAIL_CLOSED,
    val identityStrategy: RateLimitIdentityStrategy = RateLimitIdentityStrategy.USER
) {
    internal fun validate(name: String) {
        require(capacity > 0) { "Rate-limit policy '$name' capacity must be greater than zero" }
        require(refillTokens > 0) { "Rate-limit policy '$name' refill-tokens must be greater than zero" }
        require(refillPeriod > Duration.ZERO) {
            "Rate-limit policy '$name' refill-period must be positive"
        }
        require(dailyQuota == null || dailyQuota > 0) {
            "Rate-limit policy '$name' daily-quota must be greater than zero"
        }
        require(concurrencyLimit == null || concurrencyLimit > 0) {
            "Rate-limit policy '$name' concurrency-limit must be greater than zero"
        }
        require(globalConcurrencyLimit == null || globalConcurrencyLimit > 0) {
            "Rate-limit policy '$name' global-concurrency-limit must be greater than zero"
        }
        require(
            concurrencyLeaseDuration >= MINIMUM_LEASE &&
                concurrencyLeaseDuration <= MAXIMUM_LEASE
        ) {
            "Rate-limit policy '$name' concurrency-lease-duration must be between $MINIMUM_LEASE and $MAXIMUM_LEASE"
        }
    }

    companion object {
        private val MINIMUM_LEASE = Duration.ofSeconds(1)
        private val MAXIMUM_LEASE = Duration.ofMinutes(30)
    }
}

enum class RateLimitFailureMode {
    FAIL_CLOSED,
    FAIL_OPEN
}

enum class RateLimitIdentityStrategy {
    IP {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.IP)
    },
    EMAIL_AND_IP {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.EMAIL_AND_IP)
    },
    EMAIL {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.EMAIL)
    },
    USER {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.USER)
    },
    USER_AND_RESOURCE {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.USER_AND_RESOURCE)
    },
    REFRESH_SESSION {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.REFRESH_SESSION)
    },
    GUEST_TOKEN_AND_IP {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.GUEST_TOKEN_AND_IP)
    },
    GLOBAL {
        override val permittedSubjectTypes = setOf(RateLimitSubjectTypes.GLOBAL)
    };

    abstract val permittedSubjectTypes: Set<String>
}

@Configuration
@EnableConfigurationProperties(RateLimitProperties::class)
class RateLimitConfiguration {
    @Bean
    fun rateLimitPolicyConfigurationValidator(
        properties: RateLimitProperties
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        properties.validateRequiredPolicies()
    }
}
