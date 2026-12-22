package com.duit.provider

import jakarta.annotation.PostConstruct
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.util.Base64
import java.time.Duration

@Component
class ProviderConfigurationValidator(private val env: Environment) {
    @PostConstruct
    fun validate() {
        val production = env.activeProfiles.any { it in setOf("prod", "production") }
        val receipt = selector("ai.provider", "gemini")
        val insight = selector("insight.ai-provider", "gemini")
        val statement = selector("statement.provider", "gemini").let {
            if (it == "ai") selector("statement.ai-provider", "gemini") else it
        }
        val gmail = selector("gmail.provider", "disabled")
        val embedding = selector("embedding.provider", "disabled")
        val ocr = selector("ocr.provider", "google-vision")
        require(listOf(receipt, insight, statement, gmail, embedding, ocr).none { it == "mock" }) {
            "Mock providers are unavailable"
        }
        setOf(receipt, insight, statement).forEach { validateAi(it, production) }
        when (embedding) {
            "huggingface" -> {
                required("embedding.huggingface.api-key")
                url("embedding.huggingface.endpoint", production)
            }
            "qwen" -> throw IllegalArgumentException("Qwen embedding API does not support the required 384-dimensional schema")
            "disabled" -> Unit
            else -> throw IllegalArgumentException("Unsupported embedding provider")
        }
        if (ocr == "sidecar") url("ocr.service.url", false)
        require(gmail in setOf("disabled", "google")) { "Unsupported Gmail provider" }
        if (gmail == "google") {
            validateAi(selector("gmail.ai-provider", "gemini"), production)
            required("gmail.client-id"); required("gmail.client-secret")
            url("gmail.oauth-base-url", production); url("gmail.api-base-url", production)
            url("gmail.redirect-uri", production); url("gmail.frontend-url", production)
            val bytes = try { Base64.getDecoder().decode(required("gmail.token-encryption-key")) }
                catch (_: Exception) { throw IllegalArgumentException("Invalid Gmail token encryption key") }
            require(bytes.size == 32) { "Gmail token encryption key must decode to 32 bytes" }
        }
        if (!env.getProperty("email.azure.endpoint").isNullOrBlank()) {
            url("email.azure.endpoint", production); url("email.password-reset-url", production)
        }
        // Budgets are intentionally fixed in Item 8; lease settings cannot silently undercut them.
        PROVIDER_OPERATION_BUDGET_SECONDS.forEach { (name, seconds) ->
            val key = "app.rate-limit.policies.$name.concurrency-lease-duration"
            env.getProperty(key, Duration::class.java)?.let {
                require(it > Duration.ofSeconds(seconds + 5)) { "$key must exceed the provider operation safety budget" }
            }
        }
    }

    private fun selector(key: String, default: String) = env.getProperty(key, default).trim().lowercase()
    private fun required(key: String): String = env.getProperty(key).orEmpty().also {
        require(it.isNotBlank() && !it.contains("placeholder", true) && !it.startsWith("your_")) { "$key must be configured" }
    }
    private fun validateAi(provider: String, production: Boolean) {
        val namespace = when (provider) {
            "mock" -> throw IllegalArgumentException("Mock providers are unavailable")
            "gemini", "qwen" -> provider
            "claude" -> "anthropic"
            // Registries validate test-injected providers separately.
            else -> { require(!production && env.activeProfiles.contains("test")) { "Unsupported AI provider" }; return }
        }
        val transport = if (provider == "gemini") env.getProperty("gemini.transport", "developer") else "developer"
        require(transport in setOf("developer", "vertex")) { "GEMINI_TRANSPORT must be developer or vertex" }
        if (transport == "vertex") {
            listOf("vertex.project", "vertex.location", "vertex.model", "vertex.external-account-file").forEach { required(it) }
        } else {
            required("$namespace.api-key")
            require(required("$namespace.model").matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,199}"))) { "$namespace.model is invalid" }
            url("$namespace.base-url", production)
        }
        if (provider == "gemini") {
            require(env.getProperty("gemini.request-timeout-seconds", Long::class.java, 30) in 1..30) {
                "Gemini request timeout must be between 1 and 30 seconds"
            }
            require(env.getProperty("gemini.max-output-tokens", Int::class.java, 1600) in 256..4096) {
                "Gemini output token bound must be between 256 and 4096"
            }
        }
    }
    private fun url(key: String, production: Boolean) {
        val uri = try { URI(required(key)) } catch (_: Exception) { throw IllegalArgumentException("$key is invalid") }
        require(uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.query == null && uri.fragment == null &&
            (!production || (uri.scheme == "https" && uri.host !in setOf("localhost", "127.0.0.1", "::1")))) {
            "$key must be an absolute provider URL with no userinfo, query, or fragment; production requires HTTPS"
        }
    }
}
