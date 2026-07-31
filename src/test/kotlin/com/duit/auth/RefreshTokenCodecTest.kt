package com.duit.auth

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RefreshTokenCodecTest {
    private val codec = RefreshTokenCodec(properties())

    @Test
    fun `tokens contain at least 256 secret bits and successors remain in one family`() {
        val token = codec.generate()
        val successor = codec.successor(token)

        assertThat(token.rawToken).isNotEqualTo(successor.rawToken)
        assertThat(token.familyKey).isEqualTo(successor.familyKey)
        assertThat(token.tokenDigest).isNotEqualTo(successor.tokenDigest)
        assertThat(token.rawToken.split('.')[2]).hasSize(43)
    }

    @Test
    fun `Redis identifiers contain neither raw token nor family selector`() {
        val token = codec.generate()
        val selector = token.rawToken.split('.')[1]

        assertThat(token.familyKey)
            .doesNotContain(token.rawToken)
            .doesNotContain(selector)
        assertThat(token.tokenDigest).doesNotContain(token.rawToken)
    }

    @Test
    fun `malformed oversized and truncated tokens are rejected`() {
        assertThat(codec.material(null)).isNull()
        assertThat(codec.material("v1.invalid")).isNull()
        assertThat(codec.material("x".repeat(500))).isNull()
        assertThat(codec.material(codec.generate().rawToken.dropLast(1))).isNull()
    }

    private fun properties() = RefreshSessionProperties(
        keySecret = "refresh-key-material-that-is-long-enough-for-hmac",
        retryEncryptionKey = "ZHVpdC10ZXN0LXJlZnJlc2gtcmV0cnkta2V5LTAwMDA=",
        allowedOrigins = listOf("https://app.example.test")
    )
}
