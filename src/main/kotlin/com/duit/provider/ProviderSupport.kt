package com.duit.provider

import io.netty.channel.ChannelOption
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.reactor.ReactorContext
import kotlin.coroutines.coroutineContext
import reactor.util.context.Context
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.http.codec.json.Jackson2JsonDecoder
import org.springframework.http.codec.json.Jackson2JsonEncoder
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.netty.http.client.HttpClient
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeoutException

enum class ProviderFailureReason { UNAVAILABLE, TIMEOUT, INVALID_RESPONSE, CONFIGURATION, REAUTH_REQUIRED }

// Deliberately carries no upstream body, URL, request, credentials, or exception cause.
class ProviderFailure(
    val reason: ProviderFailureReason = ProviderFailureReason.UNAVAILABLE,
    val status: Int? = null
) : RuntimeException("External service unavailable")

fun providerError(error: Throwable): Throwable = when (error) {
    is CancellationException, is ProviderFailure -> error
    is TimeoutException, is io.netty.handler.timeout.TimeoutException -> ProviderFailure(ProviderFailureReason.TIMEOUT)
    else -> if (error.cause is TimeoutException || error.cause is io.netty.handler.timeout.TimeoutException) {
        ProviderFailure(ProviderFailureReason.TIMEOUT)
    } else ProviderFailure()
}

fun <T> providerRegistry(providers: List<T>, name: (T) -> String): Map<String, T> {
    val grouped = providers.groupBy { name(it).trim().lowercase() }
    require(grouped.keys.none(String::isBlank) && grouped.values.all { it.size == 1 }) {
        "Provider names must be nonblank and unique ignoring case and whitespace"
    }
    return grouped.mapValues { it.value.single() }
}

fun <T : Any> Mono<T>.providerCall(seconds: Long = 30): Mono<T> =
    timeout(Duration.ofSeconds(seconds))
        .switchIfEmpty(Mono.error(ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)))
        .onErrorMap { error ->
            when (error) {
                is org.springframework.core.codec.CodecException,
                is org.springframework.core.io.buffer.DataBufferLimitException ->
                    ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
                else -> providerError(error)
            }
        }

val PROVIDER_OPERATION_BUDGET_SECONDS = mapOf(
    "receipt-processing" to 110L,
    "statement-processing" to 250L,
    "gmail-sync" to 250L,
    "insight-generation" to 90L,
    "merchant-semantic" to 20L,
    "drive-receipt" to 110L
)

internal suspend fun currentProviderDeadlineNanos(): Long? =
    coroutineContext[ReactorContext]?.context?.getOrEmpty<Long>(DEADLINE_CONTEXT_KEY)?.orElse(null)

fun <T : Any> boundProviderOperation(policyName: String, work: Mono<T>): Mono<T> =
    PROVIDER_OPERATION_BUDGET_SECONDS[policyName]?.let { work.operationDeadline(it) } ?: work

private const val DEADLINE_CONTEXT_KEY = "duit.provider.deadline"

fun <T : Any> Mono<T>.operationDeadline(seconds: Long): Mono<T> = Mono.deferContextual { context ->
    val deadline = minOf(System.nanoTime() + Duration.ofSeconds(seconds).toNanos(),
        context.getOrDefault(DEADLINE_CONTEXT_KEY, Long.MAX_VALUE)!!)
    timeout(Duration.ofSeconds(seconds))
        .contextWrite { it.put(DEADLINE_CONTEXT_KEY, deadline) }
        .onErrorMap(TimeoutException::class.java) { ProviderFailure(ProviderFailureReason.TIMEOUT) }
}

suspend fun <T : Any> providerBudget(seconds: Long, operation: suspend () -> T): T {
    val context = coroutineContext[ReactorContext]?.context ?: Context.empty()
    val deadline = minOf(System.nanoTime() + Duration.ofSeconds(seconds).toNanos(),
        context.getOrDefault(DEADLINE_CONTEXT_KEY, Long.MAX_VALUE)!!)
    return withContext(ReactorContext(context.put(DEADLINE_CONTEXT_KEY, deadline))) {
        withTimeoutOrNull(Math.multiplyExact(seconds, 1000)) { operation() }
            ?: throw ProviderFailure(ProviderFailureReason.TIMEOUT)
    }
}

object ProviderHttp {
    private val retryable = setOf(408, 429, 502, 503, 504)
    private val maximumWait = Duration.ofSeconds(2)
    // Providers add response fields at any time, so unknown ones must not fail a call.
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    // Invalid or excessive Retry-After means fail now, never retry earlier than requested.
    internal fun retryDelay(value: String?, now: Instant = Instant.now()): Duration? {
        if (value == null) return Duration.ofMillis(ThreadLocalRandom.current().nextLong(200, 401))
        val delay = try {
            val trimmed = value.trim()
            if (trimmed.matches(Regex("[0-9]+"))) Duration.ofSeconds(trimmed.toLong())
            else Duration.between(now, ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
                .coerceAtLeast(Duration.ZERO)
        } catch (_: Exception) { return null }
        return delay.takeIf { it >= Duration.ZERO && it <= maximumWait }
    }

    fun client(baseUrl: String = "", retry: Boolean = true, seconds: Long = 30, rawErrors: Boolean = false): WebClient {
        require(seconds > 0) { "Provider request timeout must be positive" }
        val http = HttpClient.create()
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000)
            .responseTimeout(Duration.ofSeconds(seconds))
            .followRedirect(false)
            .disableRetry(true) // Disable Reactor Netty's implicit TCP-abort replay.
        val builder = WebClient.builder()
            .clientConnector(ReactorClientHttpConnector(http))
            .codecs {
                it.defaultCodecs().jackson2JsonEncoder(Jackson2JsonEncoder(mapper))
                it.defaultCodecs().jackson2JsonDecoder(Jackson2JsonDecoder(mapper))
                it.defaultCodecs().maxInMemorySize(1024 * 1024)
            }
        if (baseUrl.isNotBlank()) builder.baseUrl(baseUrl.trimEnd('/'))
        if (!rawErrors) builder.filter { request, next ->
            Mono.deferContextual { context ->
                val deadline = minOf(System.nanoTime() + Duration.ofSeconds(seconds).toNanos(),
                    context.getOrDefault(DEADLINE_CONTEXT_KEY, Long.MAX_VALUE)!!)
                fun attempt(retried: Boolean): Mono<org.springframework.web.reactive.function.client.ClientResponse> =
                    next.exchange(request).flatMap { response ->
                        val status = response.statusCode().value()
                        if (response.statusCode().is2xxSuccessful) Mono.just(response)
                        else {
                            val failure = ProviderFailure(
                                if (status == 401 || status == 403) ProviderFailureReason.REAUTH_REQUIRED
                                else ProviderFailureReason.UNAVAILABLE, status
                            )
                            val wait = retryDelay(response.headers().asHttpHeaders().getFirst("Retry-After"))
                            response.releaseBody().then(Mono.defer {
                                val fits = wait != null && System.nanoTime() + wait.toNanos() + Duration.ofSeconds(1).toNanos() < deadline
                                if (retry && !retried && status in retryable && fits) {
                                    Mono.delay(wait!!).flatMap {
                                        context.getOrEmpty<ProviderMetrics.Call>(ProviderMetrics.CONTEXT_KEY)
                                            .ifPresent { it.retry() }
                                        attempt(true)
                                    }
                                } else Mono.error(failure)
                            })
                        }
                    }
                attempt(false).timeout(Duration.ofSeconds(seconds)).onErrorMap(::providerError)
            }
        }
        return builder.build()
    }
}
