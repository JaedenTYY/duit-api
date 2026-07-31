package com.duit.auth

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.validation.annotation.Validated
import java.time.Duration
import java.util.Base64
import com.duit.ratelimit.RateLimitProperties

@Validated
@ConfigurationProperties(prefix = "app.auth-session")
data class RefreshSessionProperties(
    @field:NotBlank
    val keySecret: String,
    @field:NotBlank
    val retryEncryptionKey: String,
    val idleTimeout: Duration = Duration.ofDays(7),
    val absoluteTimeout: Duration = Duration.ofDays(30),
    val duplicateRetryWindow: Duration = Duration.ofSeconds(30),
    val maxActiveFamilies: Int = 10,
    val redisTimeout: Duration = Duration.ofMillis(500),
    val allowedOrigins: List<String> = emptyList(),
    @field:Valid
    val cookie: RefreshCookieProperties = RefreshCookieProperties()
) {
    init {
        require(keySecret.toByteArray(Charsets.UTF_8).size >= MINIMUM_KEY_BYTES) {
            "app.auth-session.key-secret must contain at least $MINIMUM_KEY_BYTES UTF-8 bytes"
        }
        val encryptionKey = decodeEncryptionKey(retryEncryptionKey)
        require(
            encryptionKey.size == ENCRYPTION_KEY_BYTES &&
                encryptionKey.toSet().size >= MINIMUM_DISTINCT_KEY_BYTES
        ) {
            "app.auth-session.retry-encryption-key must be a base64-encoded $ENCRYPTION_KEY_BYTES-byte key"
        }
        require(idleTimeout in MINIMUM_SESSION_TIMEOUT..MAXIMUM_SESSION_TIMEOUT) {
            "app.auth-session.idle-timeout must be between $MINIMUM_SESSION_TIMEOUT and $MAXIMUM_SESSION_TIMEOUT"
        }
        require(absoluteTimeout in idleTimeout..MAXIMUM_SESSION_TIMEOUT) {
            "app.auth-session.absolute-timeout must be at least the idle timeout and no greater than $MAXIMUM_SESSION_TIMEOUT"
        }
        require(duplicateRetryWindow in MINIMUM_RETRY_WINDOW..MAXIMUM_RETRY_WINDOW) {
            "app.auth-session.duplicate-retry-window must be between $MINIMUM_RETRY_WINDOW and $MAXIMUM_RETRY_WINDOW"
        }
        require(maxActiveFamilies in 1..100) {
            "app.auth-session.max-active-families must be between 1 and 100"
        }
        require(redisTimeout > Duration.ZERO && redisTimeout <= MAXIMUM_REDIS_TIMEOUT) {
            "app.auth-session.redis-timeout must be positive and no greater than $MAXIMUM_REDIS_TIMEOUT"
        }
        require(allowedOrigins.isNotEmpty() && allowedOrigins.none { it == "*" }) {
            "app.auth-session.allowed-origins must contain exact origins"
        }
        allowedOrigins.forEach(::validateOrigin)
        cookie.validate(absoluteTimeout)
    }

    fun encryptionKeyBytes(): ByteArray = decodeEncryptionKey(retryEncryptionKey)

    companion object {
        const val MINIMUM_KEY_BYTES = 32
        const val ENCRYPTION_KEY_BYTES = 32
        private const val MINIMUM_DISTINCT_KEY_BYTES = 8
        private val MINIMUM_SESSION_TIMEOUT = Duration.ofMinutes(5)
        private val MAXIMUM_SESSION_TIMEOUT = Duration.ofDays(90)
        private val MINIMUM_RETRY_WINDOW = Duration.ofSeconds(5)
        private val MAXIMUM_RETRY_WINDOW = Duration.ofMinutes(2)
        private val MAXIMUM_REDIS_TIMEOUT = Duration.ofSeconds(5)

        private fun decodeEncryptionKey(value: String): ByteArray =
            try {
                Base64.getDecoder().decode(value)
            } catch (_: IllegalArgumentException) {
                ByteArray(0)
            }

        private fun validateOrigin(origin: String) {
            val uri = try {
                java.net.URI(origin)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("app.auth-session.allowed-origins contains an invalid origin")
            }
            require(
                uri.scheme in setOf("http", "https") &&
                    !uri.host.isNullOrBlank() &&
                    uri.rawPath.orEmpty() in setOf("", "/") &&
                    uri.rawQuery == null &&
                    uri.rawFragment == null &&
                    uri.userInfo == null
            ) {
                "app.auth-session.allowed-origins must contain origins without paths, credentials, queries, or fragments"
            }
        }
    }
}

data class RefreshCookieProperties(
    val name: String = "__Host-duit-refresh",
    val path: String = "/",
    val secure: Boolean = true,
    val sameSite: String = "None"
) {
    internal fun validate(absoluteTimeout: Duration) {
        require(COOKIE_NAME.matches(name)) {
            "app.auth-session.cookie.name is invalid"
        }
        require(path == "/") {
            "app.auth-session.cookie.path must be '/'"
        }
        require(sameSite.lowercase() in SUPPORTED_SAME_SITE) {
            "app.auth-session.cookie.same-site must be Strict, Lax, or None"
        }
        require(!sameSite.equals("None", ignoreCase = true) || secure) {
            "SameSite=None refresh cookies require Secure"
        }
        require(!name.startsWith("__Host-") || secure) {
            "__Host- refresh cookies require Secure"
        }
        require(!absoluteTimeout.isZero && !absoluteTimeout.isNegative)
    }

    companion object {
        private val COOKIE_NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
        private val SUPPORTED_SAME_SITE = setOf("strict", "lax", "none")
    }
}

@Configuration
@EnableConfigurationProperties(RefreshSessionProperties::class)
class RefreshSessionConfiguration {
    @Bean
    fun refreshSessionProductionValidator(
        properties: RefreshSessionProperties,
        jwtProperties: JwtProperties,
        rateLimitProperties: RateLimitProperties,
        environment: Environment
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        val retryKey = properties.encryptionKeyBytes()
        require(properties.keySecret != jwtProperties.secret) {
            "Refresh-session key secret must not reuse jwt.secret"
        }
        require(!rateLimitProperties.enabled || properties.keySecret != rateLimitProperties.keySecret) {
            "Refresh-session key secret must not reuse app.rate-limit.key-secret"
        }
        require(
            !retryKey.contentEquals(properties.keySecret.toByteArray(Charsets.UTF_8)) &&
                !retryKey.contentEquals(jwtProperties.secret.toByteArray(Charsets.UTF_8))
        ) {
            "Refresh retry encryption key must be independent from refresh-session and JWT secrets"
        }
        require(
            !rateLimitProperties.enabled ||
                !retryKey.contentEquals(rateLimitProperties.keySecret.toByteArray(Charsets.UTF_8))
        ) {
            "Refresh retry encryption key must not reuse app.rate-limit.key-secret"
        }
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            require(properties.cookie.secure) {
                "Production refresh cookies must be Secure"
            }
            require(properties.cookie.name.startsWith("__Host-")) {
                "Production refresh cookies must use the __Host- prefix"
            }
            require(properties.allowedOrigins.all { it.startsWith("https://") }) {
                "Production refresh-session origins must use HTTPS"
            }
        }
    }
}
