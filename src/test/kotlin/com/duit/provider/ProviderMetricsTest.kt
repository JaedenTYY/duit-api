package com.duit.provider

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.reactor.mono
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer
import reactor.test.StepVerifier
import java.util.concurrent.atomic.AtomicInteger

class ProviderMetricsTest {
    @Test
    fun `metrics start per subscription and bound provider labels`() {
        val registry = SimpleMeterRegistry()
        val metrics = ProviderMetrics(registry)
        val work = metrics.observeMono(ProviderOperation.STATEMENT, "untrusted-user-controlled-value") { Mono.just("ok") }
        assertTrue(registry.meters.isEmpty())
        repeat(2) { StepVerifier.create(work).expectNext("ok").verifyComplete() }
        assertEquals(2, registry.get("duit.provider.duration").tag("provider", "other").timer().count())
    }

    @Test
    fun `suspend failure retains identity and records timeout`() {
        val registry = SimpleMeterRegistry()
        val metrics = ProviderMetrics(registry)
        val failure = ProviderFailure(ProviderFailureReason.TIMEOUT)
        StepVerifier.create(mono {
            metrics.observeSuspend(ProviderOperation.OCR, "google-vision") { throw failure }
        }).expectErrorMatches { it === failure }.verify()
        assertEquals(1.0, registry.get("duit.provider.timeouts").counter().count())
        assertEquals(1, registry.get("duit.provider.duration").tag("outcome", "timeout").timer().count())
    }

    @Test
    fun `reactive cancellation is counted once without becoming success`() {
        val registry = SimpleMeterRegistry()
        val metrics = ProviderMetrics(registry)
        StepVerifier.create(metrics.observeMono(ProviderOperation.INSIGHT, "mock") { Mono.never<String>() })
            .thenCancel().verify()
        assertEquals(1, registry.get("duit.provider.duration").tag("outcome", "cancelled").timer().count())
        assertNull(registry.find("duit.provider.duration").tag("outcome", "success").timer())
    }

    @Test
    fun `retry metric counts actual retry while preserving status policy`() {
        val registry = SimpleMeterRegistry()
        val metrics = ProviderMetrics(registry)
        val calls = AtomicInteger()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { _, response ->
            if (calls.incrementAndGet() == 1) response.status(503).header("Retry-After", "0").send()
            else response.sendString(Mono.just("ok"))
        }.bindNow()
        try {
            val client = ProviderHttp.client("http://127.0.0.1:${server.port()}")
            StepVerifier.create(metrics.observeMono(ProviderOperation.STATEMENT, "mock") {
                client.get().retrieve().bodyToMono(String::class.java)
            }).expectNext("ok").verifyComplete()
            assertEquals(2, calls.get())
            assertEquals(1.0, registry.get("duit.provider.retries").counter().count())
        } finally { server.disposeNow() }
    }
}
