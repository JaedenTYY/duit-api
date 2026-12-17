package com.duit.privacy

import com.duit.gmail.GmailMessage
import com.duit.gmail.JsonAiEmailReceiptParsingProvider
import com.duit.gmail.ParsedEmailReceipt
import com.duit.receipt.ClaudeAiExtractionProvider
import com.duit.receipt.GeminiAiExtractionProvider
import com.duit.receipt.QwenAiExtractionProvider
import com.duit.statement.JsonAiStatementParsingProvider
import com.duit.statement.StatementDraftRow
import com.duit.provider.GeminiJsonTransport
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.time.Instant

class ProviderPayloadPrivacyTest {
    private val mapper = jacksonObjectMapper()
    private val documentText = "Receipt text inherently supplied by the user"
    private val prohibited = listOf(
        "00000000-0000-0000-0000-000000000123",
        "duit-account@example.test",
        "eyJhbGciOiJIUzI1NiJ9",
        "refresh-token-secret",
        "Cookie:",
        "Authorization:",
        "X-Request-ID",
        "duit:refresh:user-index"
    )

    @Test
    fun `receipt AI request builders contain document text but no application identifiers`() {
        val qwen = QwenAiExtractionProvider("provider-key", "https://example.test", "qwen", mapper)
        val claude = ClaudeAiExtractionProvider("provider-key", "https://example.test", "claude", mapper)
        val gemini = GeminiAiExtractionProvider(GeminiJsonTransport("provider-key", "https://example.test", "gemini", mapper), mapper)

        assertMinimized(mapper.writeValueAsString(qwen.buildChatCompletionRequest(documentText, 0.8)))
        assertMinimized(mapper.writeValueAsString(claude.buildMessagesRequest(documentText, 0.8)))
        assertMinimized(mapper.writeValueAsString(gemini.buildGenerateContentRequest(documentText, 0.8)))
    }

    @Test
    fun `statement and Gmail prompts contain source content but no Duit identifiers`() {
        val statement = TestStatementProvider().payload(documentText)
        val gmail = TestEmailProvider().payload(
            GmailMessage(
                messageId = "provider-message-id",
                sender = "merchant@example.test",
                subject = "Receipt",
                receivedAt = Instant.EPOCH,
                body = documentText
            )
        )

        assertMinimized(statement)
        assertMinimized(gmail)
    }

    private fun assertMinimized(payload: String) {
        assertTrue(payload.contains(documentText))
        prohibited.forEach { value ->
            assertFalse(payload.contains(value), "provider payload contained prohibited value $value")
        }
    }

    private inner class TestStatementProvider : JsonAiStatementParsingProvider(mapper) {
        override val name = "test"
        override fun parse(rawText: String): Mono<List<StatementDraftRow>> = Mono.empty()
        fun payload(rawText: String): String = prompt(rawText)
    }

    private inner class TestEmailProvider : JsonAiEmailReceiptParsingProvider(mapper) {
        override val name = "test"
        override fun parse(message: GmailMessage): Mono<ParsedEmailReceipt> = Mono.empty()
        fun payload(message: GmailMessage): String = prompt(message)
    }
}
