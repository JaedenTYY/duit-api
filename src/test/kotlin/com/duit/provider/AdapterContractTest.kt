package com.duit.provider

import com.duit.gmail.*
import com.duit.insight.*
import com.duit.statement.*
import com.duit.merchant.*
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant

class AdapterContractTest {
    private val mapper = jacksonObjectMapper()
    private fun server(body: String, operation: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { operation("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }
    private fun envelope(content: String, claude: Boolean): String = mapper.writeValueAsString(
        if (claude) mapOf("content" to listOf(mapOf("text" to content)))
        else mapOf("choices" to listOf(mapOf("message" to mapOf("content" to content))))
    )
    @Test
    fun `statement and email adapters validate real HTTP contracts without live inference`() {
        for (claude in listOf(false, true)) {
            val statement = "{\"rows\":[{\"date\":\"2026-08-01\",\"description\":\"Coffee\",\"merchantName\":\"Cafe\",\"amount\":\"5.00\",\"currency\":\"MYR\",\"direction\":\"debit\"}]}"
            server(envelope(statement, claude)) { url ->
                val provider: StatementParsingProvider = if (claude) ClaudeStatementParsingProvider(mapper,"key",url,"test") else QwenStatementParsingProvider(mapper,"key",url,"test")
                assertEquals("Cafe", provider.parse("Statement").block()!!.single().merchantName)
            }
            val receipt = "{\"merchantName\":\"Cafe\",\"amount\":\"5.00\",\"currency\":\"MYR\",\"occurredAt\":\"2026-08-01T00:00:00Z\"}"
            server(envelope(receipt, claude)) { url ->
                val provider: EmailReceiptParsingProvider = if (claude) ClaudeEmailReceiptParsingProvider(mapper,"key",url,"test") else QwenEmailReceiptParsingProvider(mapper,"key",url,"test")
                assertEquals("Cafe", provider.parse(GmailMessage("id","sender","subject",Instant.EPOCH,"receipt")).block()!!.merchantName)
            }
            server(envelope("not-json", claude)) { url ->
                val provider: StatementParsingProvider = if (claude) ClaudeStatementParsingProvider(mapper,"key",url,"test") else QwenStatementParsingProvider(mapper,"key",url,"test")
                assertThrows(ProviderFailure::class.java) { provider.parse("Statement").block() }
            }
            // The user can act on these two, so their message must survive the provider.
            for ((body, message) in listOf("{\"rows\":[]}" to "No transaction rows", statement.replace("2026-08-01", "2999-01-01") to "dated after today")) {
                server(envelope(body, claude)) { url ->
                    val provider: StatementParsingProvider = if (claude) ClaudeStatementParsingProvider(mapper,"key",url,"test") else QwenStatementParsingProvider(mapper,"key",url,"test")
                    val error = assertThrows(StatementContentException::class.java) { provider.parse("Statement").block() }
                    assertTrue(message in error.message!!)
                }
            }
        }
    }
    @Test
    fun `Hugging Face validates returned dimensions and Qwen missing data is rejected`() {
        for (size in listOf(383,384,385)) server(mapper.writeValueAsString(List(size) { 0.25 })) { url ->
            val provider = HuggingFaceEmbeddingProvider("key", url)
            if (size == 384) assertEquals(384, runBlocking { provider.getEmbedding("商店 Cafe") }.size)
            else assertThrows(ProviderFailure::class.java) { runBlocking { provider.getEmbedding("Cafe") } }
        }
        server("{}") { url ->
            assertThrows(ProviderFailure::class.java) { runBlocking { QwenEmbeddingProvider("key",url).getEmbedding("Cafe") } }
        }
    }
}
