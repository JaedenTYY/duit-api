package com.duit.insight

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import com.duit.provider.*
import reactor.core.publisher.Mono
import java.math.BigDecimal

interface WeeklyInsightAiProvider {
    val name: String
    fun generate(prompt: String): Mono<String>
}

@Component
class QwenWeeklyInsightAiProvider(
    @Value("\${qwen.api-key:}") private val apiKey: String,
    @Value("\${qwen.base-url:https://dashscope-intl.aliyuncs.com/compatible-mode/v1}") baseUrl: String,
    @Value("\${qwen.model:qwen-plus}") private val model: String
) : WeeklyInsightAiProvider {
    override val name = "qwen"
    private val client = ProviderHttp.client(baseUrl)

    override fun generate(prompt: String): Mono<String> {
        if (apiKey.isBlank()) {
            return Mono.error(InsightGenerationException("Qwen insight provider is not configured"))
        }
        return client.post()
            .uri("/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "messages" to listOf(
                        mapOf("role" to "system", "content" to SYSTEM_PROMPT),
                        mapOf("role" to "user", "content" to prompt)
                    ),
                    "temperature" to BigDecimal("0.2"),
                    "response_format" to mapOf("type" to "json_object")
                )
            )
            .retrieve()
            .bodyToMono(QwenInsightResponse::class.java)
            .providerCall()
            .map { response ->
                response.choices.firstOrNull()?.message?.content
                    ?: throw InsightGenerationException("Qwen returned no insight content")
            }
            .onErrorMap { error ->
                if (error is InsightGenerationException) error
                else providerError(error)
            }
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "You are a careful personal finance assistant. Return only valid JSON and never invent financial facts."
    }
}

@Component
class ClaudeWeeklyInsightAiProvider(
    @Value("\${anthropic.api-key:}") private val apiKey: String,
    @Value("\${anthropic.base-url:https://api.anthropic.com}") baseUrl: String,
    @Value("\${anthropic.model:claude-sonnet-4-20250514}") private val model: String
) : WeeklyInsightAiProvider {
    override val name = "claude"
    private val client = ProviderHttp.client(baseUrl)

    override fun generate(prompt: String): Mono<String> {
        if (apiKey.isBlank()) {
            return Mono.error(InsightGenerationException("Claude insight provider is not configured"))
        }
        return client.post()
            .uri("/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "max_tokens" to 1024,
                    "temperature" to BigDecimal("0.2"),
                    "system" to SYSTEM_PROMPT,
                    "messages" to listOf(mapOf("role" to "user", "content" to prompt))
                )
            )
            .retrieve()
            .bodyToMono(ClaudeInsightResponse::class.java)
            .providerCall()
            .map { response ->
                response.content.firstOrNull()?.text
                    ?: throw InsightGenerationException("Claude returned no insight content")
            }
            .onErrorMap { error ->
                if (error is InsightGenerationException) error
                else providerError(error)
            }
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "You are a careful personal finance assistant. Return only valid JSON and never invent financial facts."
    }
}

@Component
class GeminiWeeklyInsightAiProvider(
    private val transport: GeminiJsonTransport
) : WeeklyInsightAiProvider {
    override val name = "gemini"

    override fun generate(prompt: String): Mono<String> = transport.generate(null, prompt, 1600)
}

@Service
class WeeklyInsightAiService(
    providers: List<WeeklyInsightAiProvider>,
    @Value("\${insight.ai-provider:gemini}") private val configuredProvider: String
) {
    private val providersByName = providerRegistry(providers) { it.name }

    @jakarta.annotation.PostConstruct
    fun validateSelection() { selectedProvider() }

    fun selectedProvider(): WeeklyInsightAiProvider {
        val providerName = configuredProvider.trim().lowercase()
        return providersByName[providerName]
            ?: throw InsightGenerationException(
                "Unsupported insight AI provider '$providerName'. Supported providers: ${providersByName.keys.sorted()}"
            )
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenInsightResponse(val choices: List<QwenInsightChoice> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenInsightChoice(val message: QwenInsightMessage? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenInsightMessage(val content: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeInsightResponse(val content: List<ClaudeInsightContent> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeInsightContent(val text: String? = null)

class InsightGenerationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
