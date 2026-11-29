package com.duit.gmail

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import com.duit.provider.*
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.math.BigDecimal
import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.SupportedCurrency
import java.time.Instant
import java.util.Base64

interface GmailMessageProvider {
    val name: String
    fun messages(connection: GmailConnection): Flux<GmailMessage>
}

@Component
class MockGmailMessageProvider : GmailMessageProvider {
    override val name = "mock"

    override fun messages(connection: GmailConnection): Flux<GmailMessage> = Flux.fromIterable(
        listOf(
            GmailMessage(
                "mock-grabfood-20260708",
                "Grab <no-reply@grab.com>",
                "Your GrabFood e-receipt",
                Instant.parse("2026-07-08T11:30:00Z"),
                "GrabFood order from Village Park Restaurant. Total paid RM 32.80 on 8 July 2026."
            ),
            GmailMessage(
                "mock-tng-20260708",
                "TNG eWallet <noreply@tngdigital.com.my>",
                "Payment successful",
                Instant.parse("2026-07-08T13:45:00Z"),
                "You paid RM 18.50 to myNEWS using Touch 'n Go eWallet."
            ),
            GmailMessage(
                "mock-shopee-20260709",
                "Shopee <no-reply@shopee.com.my>",
                "Your Shopee order is confirmed",
                Instant.parse("2026-07-09T02:10:00Z"),
                "Shopee order MY260709. Payment amount RM 67.40. Seller: Kaison Home."
            ),
            GmailMessage(
                "mock-zus-20260709",
                "ZUS Coffee <ereceipt@zuscoffee.com>",
                "Your ZUS Coffee receipt",
                Instant.parse("2026-07-09T07:15:00Z"),
                "Iced Spanish Latte. Total MYR 13.90 at ZUS Coffee KL Sentral."
            )
        )
    )
}

@Component
class GoogleGmailMessageProvider(
    private val oauthClient: GoogleGmailOAuthClient,
    private val encryptionService: GmailTokenEncryptionService,
    @Value("\${gmail.api-base-url:https://gmail.googleapis.com}") apiBaseUrl: String = "https://gmail.googleapis.com"
) : GmailMessageProvider {
    override val name = "google"
    private val client = ProviderHttp.client(apiBaseUrl, seconds = 15)

    override fun messages(connection: GmailConnection): Flux<GmailMessage> {
        val encryptedToken = connection.encryptedRefreshToken
            ?: return Flux.error(GmailConnectionException("Gmail refresh token is unavailable"))
        val refreshToken = encryptionService.decrypt(encryptedToken)
        return oauthClient.refreshAccessToken(refreshToken)
            .flatMapMany { accessToken ->
                listMessages(accessToken, null)
                    .expand { page ->
                        page.nextPageToken?.let { listMessages(accessToken, it) } ?: Mono.empty()
                    }
                    .take(10)
                    .flatMapIterable { it.messages }
                    .take(50)
                    .flatMapSequential({ reference -> fetchMessage(accessToken, reference.id) }, 4)
            }
            .onErrorMap { error ->
                if (error is ProviderFailure && error.reason == ProviderFailureReason.REAUTH_REQUIRED) {
                    GmailConnectionException("Reconnect Gmail to restore access")
                } else if (error is GmailConnectionException) error
                else providerError(error)
            }
    }

    private fun listMessages(accessToken: String, pageToken: String?): Mono<GmailMessageListResponse> =
        client.get().uri { builder ->
            builder.path("/gmail/v1/users/me/messages")
                .queryParam("maxResults", 50)
                .queryParam("q", "newer_than:30d (receipt OR order OR payment OR paid)")
            if (pageToken != null) builder.queryParam("pageToken", pageToken)
            builder.build()
        }.headers { it.setBearerAuth(accessToken) }
            .retrieve().bodyToMono(GmailMessageListResponse::class.java).providerCall(15)

    private fun fetchMessage(accessToken: String, messageId: String): Mono<GmailMessage> =
        client.get()
            .uri("/gmail/v1/users/me/messages/{id}?format=full", messageId)
            .headers { it.setBearerAuth(accessToken) }
            .retrieve()
            .bodyToMono(GoogleGmailMessage::class.java)
            .providerCall(15)
            .map { message ->
                val headers = message.payload.headers.associate {
                    it.name.lowercase() to it.value
                }
                GmailMessage(
                    messageId = message.id,
                    sender = headers["from"].orEmpty().take(320),
                    subject = headers["subject"].orEmpty().take(500),
                    receivedAt = Instant.ofEpochMilli(message.internalDate.toLong()),
                    body = extractBody(message.payload).take(MAX_TRANSIENT_BODY_LENGTH)
                )
            }

    private fun extractBody(part: GmailPayload): String {
        val plainPart = sequenceOf(part)
            .plus(allParts(part))
            .firstOrNull { it.mimeType.equals("text/plain", ignoreCase = true) && it.body.data != null }
        val selected = plainPart ?: sequenceOf(part).plus(allParts(part))
            .firstOrNull { it.body.data != null }
        val decoded = selected?.body?.data?.let(::decodeBody).orEmpty()
        return if (selected?.mimeType.equals("text/html", ignoreCase = true)) {
            decoded.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        } else {
            decoded
        }
    }

    private fun allParts(part: GmailPayload): Sequence<GmailPayload> =
        part.parts.asSequence().flatMap { child -> sequenceOf(child).plus(allParts(child)) }

    private fun decodeBody(data: String): String =
        try {
            Base64.getUrlDecoder().decode(data).toString(Charsets.UTF_8)
        } catch (error: IllegalArgumentException) {
            throw GmailValidationException("Gmail message body could not be decoded")
        }

    companion object {
        private const val MAX_TRANSIENT_BODY_LENGTH = 50_000
    }
}

@Service
class GmailMessageProviderService(
    providers: List<GmailMessageProvider>,
    @Value("\${gmail.provider:mock}") providerName: String,
    private val providerMetrics: ProviderMetrics? = null
) {
    private val selected = providerRegistry(providers) { it.name }[providerName.trim().lowercase()]
        ?: throw GmailConnectionException("GMAIL_PROVIDER must be 'mock' or 'google'")

    val providerName: String get() = selected.name
    fun messages(connection: GmailConnection): Flux<GmailMessage> =
        providerMetrics.observeFlux(ProviderOperation.GMAIL_MESSAGES, selected.name) { selected.messages(connection) }
}

interface EmailReceiptParsingProvider {
    val name: String
    fun parse(message: GmailMessage): Mono<ParsedEmailReceipt>
}

@Component
class MockEmailReceiptParsingProvider : EmailReceiptParsingProvider {
    override val name = "mock"

    override fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> {
        val parsed = when {
            message.messageId.contains("grabfood") ->
                receipt("Village Park Restaurant", "32.80", message.receivedAt)
            message.messageId.contains("tng") ->
                receipt("myNEWS", "18.50", message.receivedAt)
            message.messageId.contains("shopee") ->
                receipt("Shopee", "67.40", message.receivedAt)
            message.messageId.contains("zus") ->
                receipt("ZUS Coffee", "13.90", message.receivedAt)
            else -> return Mono.error(GmailValidationException("Mock email is not a recognised eReceipt"))
        }
        return Mono.just(parsed)
    }

    private fun receipt(merchant: String, amount: String, occurredAt: Instant) =
        ParsedEmailReceipt(merchant, BigDecimal(amount), "MYR", occurredAt)
}

abstract class JsonAiEmailReceiptParsingProvider(
    private val objectMapper: ObjectMapper
) : EmailReceiptParsingProvider {
    protected fun prompt(message: GmailMessage) = """
        Extract one payment transaction from this eReceipt email.
        Return only valid JSON:
        {
          "merchantName": "string",
          "amount": 12.34,
          "currency": "MYR",
          "occurredAt": "ISO-8601 instant"
        }
        Amount must be positive. Do not include account identifiers or invent missing data.

        Sender: ${message.sender}
        Subject: ${message.subject}
        Received: ${message.receivedAt}
        Body:
        ${message.body}
    """.trimIndent()

    protected fun parsePayload(rawJson: String): ParsedEmailReceipt {
        val payload = try {
            objectMapper.readerFor(AiEmailReceiptPayload::class.java)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue<AiEmailReceiptPayload>(rawJson)
        } catch (error: Exception) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        val merchant = payload.merchantName?.trim().orEmpty()
        if (merchant.isEmpty() || merchant.length > 255) {
            throw GmailValidationException("AI eReceipt merchant is invalid")
        }
        val amount = try {
            FinancialDecimalPolicy.validateAmount(
                payload.amount ?: throw GmailValidationException("AI eReceipt amount is invalid")
            )
        } catch (error: FinancialValidationException) {
            throw GmailValidationException("AI eReceipt amount is invalid")
        }
        val currency = try {
            SupportedCurrency.parse(payload.currency.orEmpty()).name
        } catch (error: FinancialValidationException) {
            throw GmailValidationException("AI eReceipt currency is unsupported")
        }
        val occurredAt = try {
            Instant.parse(payload.occurredAt)
        } catch (error: Exception) {
            throw GmailValidationException("AI eReceipt date is invalid")
        }
        return ParsedEmailReceipt(
            merchant,
            amount,
            currency,
            occurredAt
        )
    }
}

@Component
class QwenEmailReceiptParsingProvider(
    objectMapper: ObjectMapper,
    @Value("\${qwen.api-key:}") private val apiKey: String,
    @Value("\${qwen.base-url:https://dashscope-intl.aliyuncs.com/compatible-mode/v1}") baseUrl: String,
    @Value("\${qwen.model:qwen-plus}") private val model: String
) : JsonAiEmailReceiptParsingProvider(objectMapper) {
    override val name = "qwen"
    private val client = ProviderHttp.client(baseUrl)

    override fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> {
        if (apiKey.isBlank()) return Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
        return client.post()
            .uri("/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "messages" to listOf(
                        mapOf("role" to "system", "content" to AI_SYSTEM_PROMPT),
                        mapOf("role" to "user", "content" to prompt(message))
                    ),
                    "temperature" to BigDecimal.ZERO,
                    "response_format" to mapOf("type" to "json_object")
                )
            )
            .retrieve()
            .bodyToMono(QwenEmailResponse::class.java)
            .providerCall()
            .map {
                it.choices.firstOrNull()?.message?.content
                    ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            .map(::parsePayload)
            .onErrorMap(GmailValidationException::class.java) { ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
    }
}

@Component
class ClaudeEmailReceiptParsingProvider(
    objectMapper: ObjectMapper,
    @Value("\${anthropic.api-key:}") private val apiKey: String,
    @Value("\${anthropic.base-url:https://api.anthropic.com}") baseUrl: String,
    @Value("\${anthropic.model:claude-sonnet-4-20250514}") private val model: String
) : JsonAiEmailReceiptParsingProvider(objectMapper) {
    override val name = "claude"
    private val client = ProviderHttp.client(baseUrl)

    override fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> {
        if (apiKey.isBlank()) return Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
        return client.post()
            .uri("/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "max_tokens" to 1024,
                    "temperature" to BigDecimal.ZERO,
                    "system" to AI_SYSTEM_PROMPT,
                    "messages" to listOf(mapOf("role" to "user", "content" to prompt(message)))
                )
            )
            .retrieve()
            .bodyToMono(ClaudeEmailResponse::class.java)
            .providerCall()
            .map {
                it.content.firstOrNull()?.text
                    ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            .map(::parsePayload)
            .onErrorMap(GmailValidationException::class.java) { ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
    }
}

@Component
class GeminiEmailReceiptParsingProvider(
    objectMapper: ObjectMapper,
    private val transport: GeminiJsonTransport,
    @Value("\${gemini.max-output-tokens:1600}") private val maxOutputTokens: Int = 1600
) : JsonAiEmailReceiptParsingProvider(objectMapper) {
    override val name = "gemini"

    override fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> =
        transport.generate(AI_SYSTEM_PROMPT, prompt(message), maxOutputTokens.coerceIn(256, 4096))
            .map(::parsePayload)
            .onErrorMap(GmailValidationException::class.java) { ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
}

@Service
class EmailReceiptParsingService(
    providers: List<EmailReceiptParsingProvider>,
    @Value("\${gmail.provider:mock}") gmailProvider: String,
    @Value("\${gmail.ai-provider:qwen}") aiProvider: String,
    private val providerMetrics: ProviderMetrics? = null
) {
    private val providersByName = providerRegistry(providers) { it.name }
    private val providerName = if (gmailProvider.trim().lowercase() == "mock") {
        "mock"
    } else {
        aiProvider.trim().lowercase()
    }

    @jakarta.annotation.PostConstruct
    fun validateSelection() { require(providersByName.containsKey(providerName)) { "Unsupported Gmail AI provider" } }

    fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> {
        if (message.body.length > 50_000) return Mono.error(GmailValidationException("Email text is too large"))
        val provider = providersByName[providerName] ?: return Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
        return providerMetrics.observeMono(ProviderOperation.GMAIL_PARSE, provider.name) {
            Mono.defer { provider.parse(message) }
                .operationDeadline(35)
                .onErrorMap(java.util.concurrent.TimeoutException::class.java) { ProviderFailure(ProviderFailureReason.TIMEOUT) }
        }
    }
}

private const val AI_SYSTEM_PROMPT =
    "You extract one structured purchase from an eReceipt email. Return only valid JSON."

data class AiEmailReceiptPayload(
    val merchantName: String? = null,
    val amount: BigDecimal? = null,
    val currency: String? = null,
    val occurredAt: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GmailMessageListResponse(val messages: List<GmailMessageReference> = emptyList(), val nextPageToken: String? = null)
data class GmailMessageReference(val id: String)
@JsonIgnoreProperties(ignoreUnknown = true)
data class GoogleGmailMessage(
    val id: String,
    val internalDate: String,
    val payload: GmailPayload
)
@JsonIgnoreProperties(ignoreUnknown = true)
data class GmailPayload(
    val mimeType: String? = null,
    val headers: List<GmailHeader> = emptyList(),
    val body: GmailBody = GmailBody(),
    val parts: List<GmailPayload> = emptyList()
)
data class GmailHeader(val name: String, val value: String)
data class GmailBody(val data: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenEmailResponse(val choices: List<QwenEmailChoice> = emptyList())
data class QwenEmailChoice(val message: QwenEmailMessage? = null)
data class QwenEmailMessage(val content: String? = null)
@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeEmailResponse(val content: List<ClaudeEmailContent> = emptyList())
data class ClaudeEmailContent(val text: String? = null)
