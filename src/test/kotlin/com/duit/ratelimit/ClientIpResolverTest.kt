package com.duit.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class ClientIpResolverTest {
    private val resolver = ClientIpResolver(
        RateLimitProperties(
            trustedProxies = listOf("127.0.0.1/32", "10.0.0.0/8", "::1/128")
        )
    )

    @Test
    fun `direct clients cannot forge forwarded headers`() {
        val result = resolver.resolve(
            InetSocketAddress("203.0.113.4", 1234),
            forwardedFor = "198.51.100.8"
        )
        assertThat(result).isEqualTo("203.0.113.4")
    }

    @Test
    fun `trusted loopback proxy resolves first untrusted client from right`() {
        val result = resolver.resolve(
            InetSocketAddress("127.0.0.1", 8080),
            forwardedFor = "198.51.100.7, 10.1.2.3"
        )
        assertThat(result).isEqualTo("198.51.100.7")
    }

    @Test
    fun `standard Forwarded header supports IPv4 and bracketed IPv6`() {
        assertThat(
            resolver.resolve(
                InetSocketAddress("127.0.0.1", 8080),
                forwardedFor = null,
                forwardedHeader = "for=198.51.100.9;proto=https"
            )
        ).isEqualTo("198.51.100.9")
        assertThat(
            resolver.resolve(
                InetSocketAddress("::1", 8080),
                forwardedFor = null,
                forwardedHeader = "for=\"[2001:db8::7]:443\""
            )
        ).isEqualTo("2001:db8:0:0:0:0:0:7")
    }

    @Test
    fun `malformed trusted proxy header falls back to immediate peer`() {
        assertThat(
            resolver.resolve(
                InetSocketAddress("127.0.0.1", 8080),
                forwardedFor = "attacker.example"
            )
        ).isEqualTo("127.0.0.1")
    }

    @Test
    fun `IPv4 mapped IPv6 normalizes to IPv4`() {
        assertThat(ClientIpResolver.normalizeLiteral("::ffff:192.0.2.4"))
            .isEqualTo("192.0.2.4")
    }
}
