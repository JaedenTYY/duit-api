package com.duit.insight

import com.duit.provider.GeminiJsonTransport
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class GeminiWeeklyInsightTest {
    @Test
    fun `Gemini is selectable and generates a locally valid narrative`() {
        val mapper = jacksonObjectMapper()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val narrative = """
            {"headline":"Weekly spending snapshot","summary":"A summary of this week compared to the last.",
            "findings":["Food spending changed."],"recommendations":["Review food spending."],
            "positiveNote":"You tracked your spending.","riskLevel":"LOW"}
        """.trimIndent()
        server.createContext("/") { exchange ->
            val body = mapper.writeValueAsBytes(mapOf("candidates" to listOf(mapOf("finishReason" to "STOP", "content" to mapOf("parts" to listOf(mapOf("text" to narrative)))))))
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val provider = GeminiWeeklyInsightAiProvider(GeminiJsonTransport("test", "http://127.0.0.1:${server.address.port}", "test", mapper))
            val ai = WeeklyInsightAiService(listOf(provider), " GEMINI ")
            ai.validateSelection()
            val service = InsightNarrativeService(ai, io.mockk.mockk(), mapper)
            val result = service.parseAndValidate(ai.selectedProvider().generate("test").block()!!)
            assertEquals(RiskLevel.LOW, result.riskLevel)
            assertThrows(InsightGenerationException::class.java) {
                WeeklyInsightAiService(listOf(provider), "unknown").validateSelection()
            }
        } finally { server.stop(0) }
    }
}
