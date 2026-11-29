package com.duit.provider

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

@Component
class GeminiJsonTransport(
    @Value("\${gemini.api-key:}") private val apiKey: String,
    @Value("\${gemini.base-url}") baseUrl: String,
    @Value("\${gemini.model}") private val model: String,
    objectMapper: ObjectMapper,
    @Value("\${gemini.request-timeout-seconds:30}") private val timeoutSeconds: Long = 30
) {
    private val client = ProviderHttp.client(baseUrl, seconds = timeoutSeconds)
    private val responseReader = objectMapper.readerFor(JsonNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun generate(systemPrompt: String, prompt: String, maxOutputTokens: Int): Mono<String> {
        if (apiKey.isBlank()) return Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))

        return client.post()
            .uri("/v1beta/models/{model}:generateContent", model)
            .header("x-goog-api-key", apiKey)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to systemPrompt))),
                    "contents" to listOf(mapOf("role" to "user", "parts" to listOf(mapOf("text" to prompt)))),
                    "generationConfig" to mapOf(
                        "temperature" to 0,
                        "responseMimeType" to "application/json",
                        "maxOutputTokens" to maxOutputTokens
                    )
                )
            )
            .retrieve()
            .bodyToMono(String::class.java)
            .providerCall(timeoutSeconds)
            .map(::completedText)
    }

    private fun completedText(raw: String): String {
        val response = try {
            responseReader.readValue<JsonNode>(raw)
        } catch (_: JsonProcessingException) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        val candidate = response.path("candidates").path(0)
        if (response.path("promptFeedback").hasNonNull("blockReason") ||
            candidate.path("finishReason").textValue() != "STOP" ||
            candidate.path("safetyRatings").any { it.path("blocked").asBoolean() }
        ) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        val parts = candidate.path("content").path("parts")
        if (!parts.isArray) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        val text = parts.filterNot { it.path("thought").asBoolean() }.joinToString("") { part ->
            part.path("text").textValue() ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        return text.takeIf(String::isNotBlank) ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
    }
}
