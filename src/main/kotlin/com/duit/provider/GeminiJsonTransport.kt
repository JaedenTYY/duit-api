package com.duit.provider

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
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
    @Value("\${gemini.request-timeout-seconds:30}") private val timeoutSeconds: Long = 30,
    private val vertex: VertexAiAccess? = null
) {
    private val client = ProviderHttp.client(vertex?.baseUrl ?: baseUrl, seconds = timeoutSeconds)
    private val mapper = objectMapper
    private val responseReader = objectMapper.readerFor(JsonNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    fun generate(systemPrompt: String?, prompt: String, maxOutputTokens: Int): Mono<String> = generate(
        buildMap {
            if (systemPrompt != null) put("systemInstruction", mapOf("parts" to listOf(mapOf("text" to systemPrompt))))
            put("contents", listOf(mapOf("role" to "user", "parts" to listOf(mapOf("text" to prompt)))))
            put("generationConfig", mapOf("temperature" to 0, "responseMimeType" to "application/json",
                "maxOutputTokens" to maxOutputTokens))
        }
    )

    fun generate(payload: Any): Mono<String> = Mono.deferContextual { context ->
        val call = context.getOrEmpty<ProviderMetrics.Call>(ProviderMetrics.CONTEXT_KEY).orElse(null)
        val transport = if (vertex != null) "vertex" else "developer"
        val response = if (vertex != null) {
            val access = vertex
            access.token().flatMap { token ->
                val body: ObjectNode = mapper.valueToTree(payload)
                val config = body.get("generationConfig") as ObjectNode
                if (access.model == "gemini-3.5-flash-lite") {
                    config.remove("temperature")
                    config.putObject("thinkingConfig").put("thinkingLevel", "MINIMAL")
                }
                client.post().uri(access.path).headers { it.setBearerAuth(token) }
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(body).retrieve().bodyToMono(String::class.java)
            }
        } else if (apiKey.isNotBlank()) {
            client.post().uri("/v1beta/models/{model}:generateContent", model)
                .header("x-goog-api-key", apiKey).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload).retrieve().bodyToMono(String::class.java)
        } else Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))

        response.providerCall(timeoutSeconds)
            .map { completedText(it, transport, call) }
            .doOnError(ProviderFailure::class.java) { call?.geminiFailure(transport, it) }
    }

    private fun completedText(raw: String, transport: String, call: ProviderMetrics.Call?): String {
        val response = try {
            responseReader.readValue<JsonNode>(raw)
        } catch (_: JsonProcessingException) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        call?.geminiTokens(transport, response.path("usageMetadata"))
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
