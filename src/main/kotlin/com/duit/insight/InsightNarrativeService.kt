package com.duit.insight

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Service
import com.duit.provider.*
import reactor.core.publisher.Mono

@Service
class InsightNarrativeService(
    private val aiService: WeeklyInsightAiService,
    private val promptBuilder: WeeklyInsightPromptBuilder,
    private val objectMapper: ObjectMapper,
    private val providerMetrics: ProviderMetrics? = null
) {
    fun generate(snapshot: WeeklySpendingSnapshot): Mono<InsightNarrative> {
        val provider = aiService.selectedProvider()

        return providerMetrics.observeMono(ProviderOperation.INSIGHT, provider.name) {
            Mono.defer { provider.generate(promptBuilder.build(snapshot)) }
                .operationDeadline(35)
                .map(::parseAndValidate)
                .onErrorMap(InsightGenerationException::class.java) { ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
                .onErrorMap(java.util.concurrent.TimeoutException::class.java) { ProviderFailure(ProviderFailureReason.TIMEOUT) }
        }
    }

    fun parseAndValidate(rawJson: String): InsightNarrative {
        val payload = try {
            objectMapper.readerFor(AiNarrativePayload::class.java)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue<AiNarrativePayload>(rawJson)
        } catch (error: Exception) {
            throw InsightGenerationException("Insight AI returned invalid JSON", error)
        }

        val headline = requiredText(payload.headline, "headline", 120)
        val summary = requiredText(payload.summary, "summary", 300)
        val findings = validateList(payload.findings, "findings")
        val recommendations = validateList(payload.recommendations, "recommendations")
        val positiveNote = requiredText(payload.positiveNote, "positiveNote", 200)
        val riskLevel = try {
            RiskLevel.valueOf(payload.riskLevel?.trim()?.uppercase().orEmpty())
        } catch (error: IllegalArgumentException) {
            throw InsightGenerationException("Insight AI returned an invalid riskLevel", error)
        }

        return InsightNarrative(
            headline = headline,
            summary = summary,
            findings = findings,
            recommendations = recommendations,
            positiveNote = positiveNote,
            riskLevel = riskLevel
        )
    }

    private fun requiredText(value: String?, field: String, maxLength: Int): String {
        val normalized = value?.trim().orEmpty()
        if (normalized.isEmpty() || normalized.length > maxLength) {
            throw InsightGenerationException("Insight AI returned an invalid $field")
        }
        return normalized
    }

    private fun validateList(values: List<String>?, field: String): List<String> {
        if (values.isNullOrEmpty() || values.size > 5) {
            throw InsightGenerationException("Insight AI returned an invalid $field list")
        }
        return values.map { requiredText(it, field, 160) }
    }
}

data class AiNarrativePayload(
    val headline: String? = null,
    val summary: String? = null,
    val findings: List<String>? = null,
    val recommendations: List<String>? = null,
    val positiveNote: String? = null,
    val riskLevel: String? = null
)
