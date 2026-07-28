package com.duit.ratelimit

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@Component
class RateLimitMetrics(
    private val registry: MeterRegistry
) {
    private val counters = ConcurrentHashMap<String, Counter>()
    private val active = ConcurrentHashMap<String, AtomicInteger>()

    fun rate(policy: String, outcome: String, retryAfter: Duration = Duration.ZERO) {
        counter("duit_rate_limit_decisions_total", policy, outcome).increment()
        if (!retryAfter.isZero) {
            registry.summary(
                "duit_rate_limit_retry_after_seconds",
                "policy", policy
            ).record(retryAfter.seconds.coerceAtLeast(1).toDouble())
        }
    }

    fun quota(policy: String, outcome: String) {
        counter("duit_quota_decisions_total", policy, outcome).increment()
    }

    fun lease(policy: String, outcome: String) {
        counter("duit_concurrency_lease_decisions_total", policy, outcome).increment()
    }

    fun protectedOperationStarted(policy: String) {
        activeGauge(policy).incrementAndGet()
    }

    fun protectedOperationFinished(policy: String) {
        activeGauge(policy).updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    private fun counter(name: String, policy: String, outcome: String): Counter =
        counters.computeIfAbsent("$name:$policy:$outcome") {
            Counter.builder(name)
                .tag("policy", policy)
                .tag("outcome", outcome)
                .register(registry)
        }

    private fun activeGauge(policy: String): AtomicInteger =
        active.computeIfAbsent(policy) {
            AtomicInteger().also { value ->
                Gauge.builder("duit_concurrency_active_local", value) { it.get().toDouble() }
                    .tag("policy", policy)
                    .register(registry)
            }
        }
}
