package com.duit.insight

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono

@Service
class InsightNarrativeService(
    private val aiService: WeeklyInsightAiService,
    private val promptBuilder: WeeklyInsightPromptBuilder,
    private val objectMapper: ObjectMapper
) {
    private val logger = LoggerFactory.getLogger(InsightNarrativeService::class.java)

    fun generate(snapshot: WeeklySpendingSnapshot): Mono<InsightNarrative> {
        val provider = try {
            aiService.selectedProvider()
        } catch (error: Exception) {
            return Mono.just(fallback(snapshot))
        }

        return provider.generate(promptBuilder.build(snapshot))
            .map(::parseAndValidate)
            .onErrorResume { error ->
                logger.warn(
                    "Weekly insight AI provider {} failed validation or generation; using rule-based fallback: {}",
                    provider.name,
                    error.message
                )
                Mono.just(fallback(snapshot))
            }
    }

    fun parseAndValidate(rawJson: String): InsightNarrative {
        val payload = try {
            objectMapper.readValue<AiNarrativePayload>(rawJson)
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

    fun fallback(snapshot: WeeklySpendingSnapshot): InsightNarrative {
        val current = snapshot.current.total
            .setScale(2, java.math.RoundingMode.HALF_UP)
            .toPlainString()
        val comparison = if (snapshot.previous.total.signum() == 0) {
            null
        } else {
            snapshot.current.total.subtract(snapshot.previous.total)
                .multiply(java.math.BigDecimal("100"))
                .divide(snapshot.previous.total, 1, java.math.RoundingMode.HALF_UP)
        }
        val topCategory = snapshot.currentCategories.firstOrNull()

        val headline = when {
            snapshot.current.transactionCount == 0L -> "No spending recorded in the last seven days"
            comparison != null && comparison > java.math.BigDecimal("5.0") -> "Your spending increased this week"
            comparison != null && comparison < java.math.BigDecimal("-5.0") -> "Your spending decreased this week"
            else -> "Your weekly spending stayed fairly steady"
        }
        val summary = when {
            comparison == null -> "You spent RM $current in the last seven days; there is no earlier spending baseline yet."
            comparison.signum() >= 0 -> "You spent RM $current in the last seven days, ${comparison.abs()}% more than the previous week."
            else -> "You spent RM $current in the last seven days, ${comparison.abs()}% less than the previous week."
        }
        val finding = topCategory?.let {
            "${it.categoryName} was your largest category at RM ${
                it.amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
            }."
        } ?: "There are no category patterns to review yet."
        val recommendation = topCategory?.let {
            "Review your ${it.categoryName} spending and choose a realistic limit for the next seven days."
        } ?: "Keep recording transactions to build a useful weekly comparison."

        return InsightNarrative(
            headline = headline,
            summary = summary,
            findings = listOf(finding),
            recommendations = listOf(recommendation),
            positiveNote = "Reviewing spending regularly makes changes easier to spot early.",
            riskLevel = when {
                comparison != null && comparison >= java.math.BigDecimal("50.0") -> RiskLevel.HIGH
                comparison != null && comparison >= java.math.BigDecimal("20.0") -> RiskLevel.MEDIUM
                else -> RiskLevel.LOW
            }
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
