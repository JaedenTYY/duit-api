package com.duit.auth

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

@Component
class SessionSecurityMetrics(
    private val registry: MeterRegistry
) {
    private val refreshCounters = ConcurrentHashMap<String, Counter>()
    private val securityCounters = ConcurrentHashMap<String, Counter>()
    private val refreshTimer = Timer.builder("duit_auth_refresh_latency")
        .register(registry)

    fun refresh(outcome: String) {
        refreshCounters.computeIfAbsent(outcome) {
            Counter.builder("duit_auth_refresh_total")
                .tag("outcome", outcome)
                .register(registry)
        }.increment()
    }

    fun familyRevoked(reason: String) {
        securityCounters.computeIfAbsent("revoked:$reason") {
            Counter.builder("duit_auth_refresh_family_revoked_total")
                .tag("reason", reason)
                .register(registry)
        }.increment()
    }

    fun csrfDenied() {
        securityCounter("csrf_denied").increment()
    }

    fun originDenied() {
        securityCounter("origin_denied").increment()
    }

    fun recordRefreshLatency(duration: Duration) {
        refreshTimer.record(duration)
    }

    private fun securityCounter(outcome: String): Counter =
        securityCounters.computeIfAbsent(outcome) {
            Counter.builder("duit_auth_session_security_total")
                .tag("outcome", outcome)
                .register(registry)
        }
}
