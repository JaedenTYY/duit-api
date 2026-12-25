package com.duit.system

import com.duit.common.CompletedRequest
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.io.path.readText

class SystemLogTest {
    private val now = Instant.parse("2026-12-25T17:00:00Z")
    private val log = SystemLog(mockk(), mockk(), Clock.fixed(now, ZoneOffset.UTC))

    @AfterEach
    fun detach() = log.close()

    @Test
    fun `requests are added up by Malaysian day, route and result`() {
        repeat(2) { request("/bills/{id}", 200, 30) }
        request("/bills/{id}", 404, 10)
        request("/actuator/health", 200)
        request("/bills/{id}", 200, method = "OPTIONS")
        request("/system/overview", 200)
        request("/bills/{id}/events", 200, 600_000, streaming = true)
        val day = LocalDate.parse("2026-12-26")
        assertThat(log.totals).isEqualTo(
            mapOf(
                RequestKey(day, "GET", "/bills/{id}", 200) to RequestTotal(2, 60),
                RequestKey(day, "GET", "/bills/{id}", 404) to RequestTotal(1, 10)
            )
        )
        assertThat(log.errors).isEmpty()
        request("/x", 405, method = "mei@example.test")
        assertThat(log.totals.keys.map { it.method }).containsOnly("GET", "OTHER")
    }

    @Test
    fun `an error keeps its class and code line, never its words`() {
        val failure = IllegalStateException("Mei paid RM 42.00", RuntimeException("mei@example.test"))
        request("/receipt/upload", 500, failure = failure)
        val saved = log.errors.single()
        assertThat(saved.errorType).isEqualTo("IllegalStateException: RuntimeException")
        assertThat(saved.location).startsWith("SystemLogTest.kt:")
        assertThat(saved.toString()).doesNotContain("Mei", "mei@", "42.00")
    }

    @Test
    fun `background failures keep the fixed wording without the values put into it`() {
        LoggerFactory.getLogger("com.duit.email.AzureEmailClient").warn("Could not send {}: {}", "mei@example.test", "RM 42.00")
        LoggerFactory.getLogger("com.duit.email.AzureEmailClient").info("Nothing wrong")
        LoggerFactory.getLogger("org.example.Library").error("Failed for mei@example.test", RuntimeException("RM 42.00"))
        LoggerFactory.getLogger("org.example.Library").warn("Only a library warning")
        assertThat(log.errors.map { listOf(it.source, it.message, it.errorType) }).containsExactly(
            listOf("AzureEmailClient", "Could not send …", null), listOf("Library", null, "RuntimeException")
        )
    }

    /** The dashboard shows the wording of our own warnings, so a value inside the wording would show up there. */
    @Test
    fun `no warning or error puts a value inside its wording`() {
        val call = Regex("""\blog(?:ger)?\.(?:warn|error)\(\s*"(?:[^"\\]|\\.)*\$""")
        val violations = Files.walk(Path.of("src/main/kotlin")).filter { it.toString().endsWith(".kt") }
            .filter { call.containsMatchIn(it.readText()) }.toList()
        assertThat(violations).isEmpty()
    }

    @Test
    fun `the web server knows the pages that emails link to`() {
        val pages = Path.of("deploy/single-vm/frontend.caddy").readText().lines().single { it.trim().startsWith("path / ") }.split(' ')
        assertThat(pages).contains("/confirm-email", "/reset-password", "/admin", "/login")
    }

    private fun request(
        route: String, status: Int, ms: Long = 5, method: String = "GET", streaming: Boolean = false, failure: Throwable? = null
    ) = log.completed(CompletedRequest(UUID.randomUUID(), now, method, route, status, ms, streaming, failure))
}
