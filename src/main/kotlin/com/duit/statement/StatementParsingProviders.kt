package com.duit.statement

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.SupportedCurrency

interface StatementParsingProvider {
    val name: String
    fun parse(rawText: String): Mono<List<StatementDraftRow>>
}

@Component
class MockStatementParsingProvider : StatementParsingProvider {
    override val name = "mock"

    override fun parse(rawText: String): Mono<List<StatementDraftRow>> = Mono.just(
        listOf(
            row("2026-07-02", "DUITNOW QR ZUS COFFEE KL SENTRAL", "ZUS Coffee", "13.90", StatementDirection.debit),
            row("2026-07-03", "MYDEBIT 99 SPEEDMART BANGSAR", "99 Speedmart", "48.35", StatementDirection.debit),
            row("2026-07-05", "GRAB ECOMMERCE PETALING JAYA", "Grab", "22.40", StatementDirection.debit),
            row("2026-07-07", "SALARY CREDIT DUIT SDN BHD", "Duit Sdn Bhd", "3200.00", StatementDirection.credit),
            row("2026-07-08", "FPX PAYMENT TNB BILL", "Tenaga Nasional", "118.60", StatementDirection.debit)
        )
    )

    private fun row(
        date: String,
        description: String,
        merchant: String,
        amount: String,
        direction: StatementDirection
    ) = StatementDraftRow(
        occurredAt = LocalDate.parse(date).atTime(LocalTime.NOON)
            .atZone(ZoneId.of("Asia/Kuala_Lumpur")).toInstant(),
        description = description,
        merchantName = merchant,
        amount = BigDecimal(amount),
        currency = "MYR",
        direction = direction
    )
}

abstract class JsonAiStatementParsingProvider(
    private val objectMapper: ObjectMapper
) : StatementParsingProvider {
    protected fun parsePayload(rawJson: String): List<StatementDraftRow> {
        val payload = try {
            objectMapper.readValue<StatementAiPayload>(rawJson)
        } catch (error: Exception) {
            throw StatementValidationException("AI provider returned invalid statement JSON")
        }
        if (payload.rows.isEmpty()) {
            throw StatementValidationException("No transaction rows were found in the statement")
        }
        return payload.rows.mapIndexed { index, row ->
            val date = try {
                LocalDate.parse(row.date)
            } catch (error: Exception) {
                throw StatementValidationException("AI statement row ${index + 1} has an invalid date")
            }
            val amount = row.amount ?: throw StatementValidationException(
                "AI statement row ${index + 1} has an invalid amount"
            )
            val direction = try {
                StatementDirection.valueOf(row.direction?.trim()?.lowercase().orEmpty())
            } catch (error: IllegalArgumentException) {
                throw StatementValidationException("AI statement row ${index + 1} has an invalid direction")
            }
            val description = required(row.description, "description", index, 500)
            val merchant = required(row.merchantName, "merchantName", index, 255)
            val normalizedAmount = try {
                FinancialDecimalPolicy.validateAmount(amount)
            } catch (error: FinancialValidationException) {
                throw StatementValidationException("AI statement row ${index + 1} has an invalid amount")
            }
            val currency = try {
                SupportedCurrency.parse(row.currency.orEmpty()).name
            } catch (error: FinancialValidationException) {
                throw StatementValidationException("AI statement row ${index + 1} has an unsupported currency")
            }
            StatementDraftRow(
                occurredAt = date.atTime(LocalTime.NOON).atZone(STATEMENT_ZONE).toInstant(),
                description = description,
                merchantName = merchant,
                amount = normalizedAmount,
                currency = currency,
                direction = direction
            )
        }
    }

    private fun required(value: String?, field: String, index: Int, maxLength: Int): String {
        val normalized = value?.trim().orEmpty()
        if (normalized.isEmpty() || normalized.length > maxLength) {
            throw StatementValidationException("AI statement row ${index + 1} has an invalid $field")
        }
        return normalized
    }

    protected fun prompt(rawText: String) = """
        Extract bank statement transaction rows from the text below.
        Return only valid JSON in this exact shape:
        {
          "rows": [{
            "date": "YYYY-MM-DD",
            "description": "string",
            "merchantName": "clean merchant name",
            "amount": 12.34,
            "currency": "MYR",
            "direction": "debit" or "credit"
          }]
        }
        Amount must always be positive. Use direction to distinguish money out from money in.
        Do not invent missing rows or account details.

        Statement text:
        $rawText
    """.trimIndent()

    companion object {
        private val STATEMENT_ZONE = ZoneId.of("Asia/Kuala_Lumpur")
    }
}

@Component
class QwenStatementParsingProvider(
    objectMapper: ObjectMapper,
    @Value("\${qwen.api-key:}") private val apiKey: String,
    @Value("\${qwen.base-url:https://dashscope-intl.aliyuncs.com/compatible-mode/v1}") baseUrl: String,
    @Value("\${qwen.model:qwen-plus}") private val model: String
) : JsonAiStatementParsingProvider(objectMapper) {
    override val name = "qwen"
    private val client = WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build()

    override fun parse(rawText: String): Mono<List<StatementDraftRow>> {
        if (apiKey.isBlank()) return Mono.error(StatementValidationException("Qwen API key is not configured"))
        return client.post()
            .uri("/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "messages" to listOf(
                        mapOf("role" to "system", "content" to SYSTEM_PROMPT),
                        mapOf("role" to "user", "content" to prompt(rawText))
                    ),
                    "temperature" to BigDecimal.ZERO,
                    "response_format" to mapOf("type" to "json_object")
                )
            )
            .retrieve()
            .bodyToMono(QwenStatementResponse::class.java)
            .map { response ->
                response.choices.firstOrNull()?.message?.content
                    ?: throw StatementValidationException("Qwen returned no statement content")
            }
            .map(::parsePayload)
    }
}

@Component
class ClaudeStatementParsingProvider(
    objectMapper: ObjectMapper,
    @Value("\${anthropic.api-key:}") private val apiKey: String,
    @Value("\${anthropic.base-url:https://api.anthropic.com}") baseUrl: String,
    @Value("\${anthropic.model:claude-sonnet-4-20250514}") private val model: String
) : JsonAiStatementParsingProvider(objectMapper) {
    override val name = "claude"
    private val client = WebClient.builder().baseUrl(baseUrl.trimEnd('/')).build()

    override fun parse(rawText: String): Mono<List<StatementDraftRow>> {
        if (apiKey.isBlank()) return Mono.error(StatementValidationException("Claude API key is not configured"))
        return client.post()
            .uri("/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                mapOf(
                    "model" to model,
                    "max_tokens" to 4096,
                    "temperature" to BigDecimal.ZERO,
                    "system" to SYSTEM_PROMPT,
                    "messages" to listOf(mapOf("role" to "user", "content" to prompt(rawText)))
                )
            )
            .retrieve()
            .bodyToMono(ClaudeStatementResponse::class.java)
            .map { response ->
                response.content.firstOrNull()?.text
                    ?: throw StatementValidationException("Claude returned no statement content")
            }
            .map(::parsePayload)
    }
}

@Service
class StatementParsingService(
    providers: List<StatementParsingProvider>,
    @Value("\${statement.provider:mock}") private val statementProvider: String,
    @Value("\${ai.provider:claude}") private val aiProvider: String
) {
    private val providersByName = providers.associateBy { it.name }

    fun isMockMode(): Boolean = statementProvider.trim().lowercase() == "mock"

    fun parse(rawText: String): Mono<List<StatementDraftRow>> {
        val configured = statementProvider.trim().lowercase()
        val providerName = when (configured) {
            "mock" -> "mock"
            "ai" -> aiProvider.trim().lowercase()
            else -> return Mono.error(
                StatementValidationException("STATEMENT_PROVIDER must be 'mock' or 'ai'")
            )
        }
        val provider = providersByName[providerName]
            ?: return Mono.error(StatementValidationException("Unsupported statement AI provider '$providerName'"))
        return provider.parse(rawText)
    }
}

private const val SYSTEM_PROMPT =
    "You extract structured transactions from bank statement text. Return only valid JSON and omit account identifiers."

data class StatementAiPayload(val rows: List<StatementAiRow> = emptyList())
data class StatementAiRow(
    val date: String? = null,
    val description: String? = null,
    val merchantName: String? = null,
    val amount: BigDecimal? = null,
    val currency: String? = null,
    val direction: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenStatementResponse(val choices: List<QwenStatementChoice> = emptyList())
@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenStatementChoice(val message: QwenStatementMessage? = null)
@JsonIgnoreProperties(ignoreUnknown = true)
data class QwenStatementMessage(val content: String? = null)
@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeStatementResponse(val content: List<ClaudeStatementContent> = emptyList())
@JsonIgnoreProperties(ignoreUnknown = true)
data class ClaudeStatementContent(val text: String? = null)
