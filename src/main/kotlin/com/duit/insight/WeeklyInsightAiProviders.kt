package com.duit.insight

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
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
    private val client = WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build()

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
            .map { response ->
                response.choices.firstOrNull()?.message?.content
                    ?: throw InsightGenerationException("Qwen returned no insight content")
            }
            .onErrorMap { error ->
                if (error is InsightGenerationException) error
                else InsightGenerationException("Qwen insight request failed", error)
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
    private val client = WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build()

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
            .map { response ->
                response.content.firstOrNull()?.text
                    ?: throw InsightGenerationException("Claude returned no insight content")
            }
            .onErrorMap { error ->
                if (error is InsightGenerationException) error
                else InsightGenerationException("Claude insight request failed", error)
            }
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "You are a careful personal finance assistant. Return only valid JSON and never invent financial facts."
    }
}

@Component
class MockWeeklyInsightAiProvider : WeeklyInsightAiProvider {
    override val name = "mock"

    override fun generate(prompt: String): Mono<String> = Mono.just(
        """
        {
          "headline": "Your weekly spending snapshot is ready",
          "summary": "Your latest seven days have been compared with the previous week.",
          "findings": ["Your category mix shows where most of this week's spending went."],
          "recommendations": ["Review your largest category and set a realistic limit for next week."],
          "positiveNote": "A weekly review is a strong step toward more intentional spending.",
          "riskLevel": "LOW"
        }
        """.trimIndent()
    )
}

@Service
class WeeklyInsightAiService(
    providers: List<WeeklyInsightAiProvider>,
    @Value("\${ai.provider:claude}") private val configuredProvider: String,
    @Value("\${app.mock-ai:false}") private val mockAi: Boolean
) {
    private val providersByName = providers.associateBy { it.name.lowercase() }

    fun selectedProvider(): WeeklyInsightAiProvider {
        val providerName = if (mockAi) "mock" else configuredProvider.trim().lowercase()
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
