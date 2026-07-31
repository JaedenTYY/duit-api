package com.duit.auth

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.time.Duration
import java.util.Base64
import com.duit.ratelimit.RateLimitProperties

class RefreshSessionPropertiesTest {
    @Test
    fun `valid production cookie contract is accepted`() {
        val properties = properties()

        assertThat(properties.cookie.name).startsWith("__Host-")
        assertThat(properties.cookie.secure).isTrue()
        assertThat(properties.cookie.sameSite).isEqualTo("None")
        assertThat(properties.encryptionKeyBytes()).hasSize(32)
    }

    @Test
    fun `SameSite None requires secure cookie and absolute expiry bounds idle expiry`() {
        assertThatIllegalArgumentException().isThrownBy {
            properties(cookie = RefreshCookieProperties("duit-refresh", "/", false, "None"))
        }.withMessageContaining("require Secure")

        assertThatIllegalArgumentException().isThrownBy {
            properties(
                idleTimeout = Duration.ofDays(30),
                absoluteTimeout = Duration.ofDays(7)
            )
        }.withMessageContaining("at least the idle timeout")
    }

    @Test
    fun `refresh secrets require independent secure material`() {
        assertThatIllegalArgumentException().isThrownBy {
            properties(keySecret = "short")
        }.withMessageContaining("at least")
        assertThatIllegalArgumentException().isThrownBy {
            properties(retryEncryptionKey = "not-base64")
        }.withMessageContaining("base64-encoded")
    }

    @Test
    fun `production requires secure host cookie and HTTPS origins`() {
        val insecureName = properties(
            cookie = RefreshCookieProperties(
                name = "duit-refresh",
                secure = true,
                sameSite = "None"
            )
        )

        assertThatIllegalArgumentException().isThrownBy {
            validator(insecureName, "prod").afterSingletonsInstantiated()
        }.withMessageContaining("__Host-")

        val httpOrigin = RefreshSessionProperties(
            keySecret = "refresh-key-material-that-is-long-enough-for-hmac",
            retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
            allowedOrigins = listOf("http://app.example.test")
        )
        assertThatIllegalArgumentException().isThrownBy {
            validator(httpOrigin, "prod").afterSingletonsInstantiated()
        }.withMessageContaining("HTTPS")
    }

    @Test
    fun `retry encryption material cannot reuse another session secret`() {
        val shared = "12345678901234567890123456789012"
        val reused = properties(
            keySecret = shared,
            retryEncryptionKey = Base64.getEncoder().encodeToString(shared.toByteArray())
        )

        assertThatIllegalArgumentException().isThrownBy {
            validator(reused, "test").afterSingletonsInstantiated()
        }.withMessageContaining("independent")
    }

    private fun properties(
        keySecret: String = "refresh-key-material-that-is-long-enough-for-hmac",
        retryEncryptionKey: String = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
        idleTimeout: Duration = Duration.ofDays(7),
        absoluteTimeout: Duration = Duration.ofDays(30),
        cookie: RefreshCookieProperties = RefreshCookieProperties()
    ) = RefreshSessionProperties(
        keySecret = keySecret,
        retryEncryptionKey = retryEncryptionKey,
        idleTimeout = idleTimeout,
        absoluteTimeout = absoluteTimeout,
        allowedOrigins = listOf("https://app.example.test"),
        cookie = cookie
    )

    private fun validator(properties: RefreshSessionProperties, profile: String) =
        RefreshSessionConfiguration().refreshSessionProductionValidator(
            properties = properties,
            jwtProperties = JwtProperties(
                secret = "jwt-signing-secret-that-is-independent-and-long-enough",
                expirySeconds = 900,
                issuer = "https://api.example.test",
                audience = "duit-web"
            ),
            rateLimitProperties = RateLimitProperties(),
            environment = MockEnvironment().apply { setActiveProfiles(profile) }
        )
}
