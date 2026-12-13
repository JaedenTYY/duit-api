package com.duit.provider

import com.fasterxml.jackson.databind.JsonNode
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.util.context.Context
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

enum class ProviderOperation { OCR, RECEIPT, STATEMENT, GMAIL_MESSAGES, GMAIL_PARSE, INSIGHT, EMBEDDING }

/** Finite labels only. Records provider-boundary elapsed time, including its configured deadline/retries. */
@Component
class ProviderMetrics(private val registry: MeterRegistry) {
    internal fun start(operation: ProviderOperation, provider: String): Call {
        val safeProvider = provider.trim().lowercase().takeIf { it in PROVIDERS } ?: "other"
        return Call(registry, operation.name.lowercase(), safeProvider)
    }

    internal class Call(private val registry: MeterRegistry, private val operation: String, private val provider: String) {
        private val sample = Timer.start(registry)
        private val finished = AtomicBoolean()
        fun finish(error: Throwable? = null, cancelled: Boolean = false) {
            if (!finished.compareAndSet(false, true)) return
            val outcome = when {
                cancelled || error is CancellationException -> "cancelled"
                error is ProviderFailure -> error.reason.name.lowercase()
                error is java.util.concurrent.TimeoutException -> "timeout"
                error != null -> "unavailable"
                else -> "success"
            }
            sample.stop(Timer.builder("duit.provider.duration")
                .tags("operation", operation, "provider", provider, "outcome", outcome).register(registry))
            if (outcome == "timeout") registry.counter("duit.provider.timeouts", "operation", operation, "provider", provider).increment()
        }
        fun geminiTokens(transport: String, usage: JsonNode) {
            for ((kind, field) in GEMINI_USAGE) {
                val count = usage.path(field)
                if (count.isIntegralNumber && count.canConvertToInt() && count.intValue() > 0) {
                    registry.counter("duit.gemini.tokens", "operation", operation, "transport", transport, "kind", kind)
                        .increment(count.doubleValue())
                }
            }
        }

        fun geminiFailure(transport: String, failure: ProviderFailure) {
            val status = failure.status?.takeIf { it in 400..599 }?.toString() ?: "none"
            registry.counter("duit.gemini.failures", "operation", operation, "transport", transport,
                "outcome", failure.reason.name.lowercase(), "http_status", status).increment()
        }

        fun retry() = registry.counter("duit.provider.retries", "operation", operation, "provider", provider, "kind", "http_status").increment()
    }

    companion object {
        internal const val CONTEXT_KEY = "duit.provider.metrics"
        private val GEMINI_USAGE = mapOf("input" to "promptTokenCount", "output" to "candidatesTokenCount",
            "thinking" to "thoughtsTokenCount", "total" to "totalTokenCount")
        private val PROVIDERS = setOf("disabled", "google", "google-vision", "sidecar", "gemini", "qwen", "claude", "huggingface")
    }
}

suspend fun <T> ProviderMetrics?.observeSuspend(operation: ProviderOperation, provider: String, work: suspend () -> T): T {
    if (this == null) return work()
    val call = start(operation, provider)
    val context = coroutineContext[ReactorContext]?.context ?: Context.empty()
    try {
        return withContext(ReactorContext(context.put(ProviderMetrics.CONTEXT_KEY, call))) { work() }
            .also { call.finish() }
    } catch (error: Throwable) {
        call.finish(error)
        throw error
    }
}

fun <T : Any> ProviderMetrics?.observeMono(operation: ProviderOperation, provider: String, work: () -> Mono<T>): Mono<T> =
    if (this == null) Mono.defer(work) else Mono.defer {
        val call = start(operation, provider)
        Mono.defer(work).doOnSuccess { call.finish() }.doOnError { call.finish(it) }
            .doOnCancel { call.finish(cancelled = true) }
            .contextWrite { it.put(ProviderMetrics.CONTEXT_KEY, call) }
    }

fun <T : Any> ProviderMetrics?.observeFlux(operation: ProviderOperation, provider: String, work: () -> Flux<T>): Flux<T> =
    if (this == null) Flux.defer(work) else Flux.defer {
        val call = start(operation, provider)
        Flux.defer(work).doOnComplete { call.finish() }.doOnError { call.finish(it) }
            .doOnCancel { call.finish(cancelled = true) }
            .contextWrite { it.put(ProviderMetrics.CONTEXT_KEY, call) }
    }
