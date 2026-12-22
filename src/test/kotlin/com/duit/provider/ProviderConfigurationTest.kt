package com.duit.provider

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

class ProviderConfigurationTest {
    @Test
    fun `CI provider fixture satisfies production validation without external calls`() {
        val values = Properties().apply {
            Files.newInputStream(Path.of("scripts/tests/fixtures/gemini-vision-smoke.env")).use { load(it) }
        }.entries.associate { it.key.toString() to it.value }
        GenericApplicationContext().use { context ->
            context.environment.apply {
                setActiveProfiles("prod")
                conversionService = ApplicationConversionService()
                propertySources.addFirst(SystemEnvironmentPropertySource("ci-provider-fixture", values))
            }
            ConfigDataApplicationContextInitializer().initialize(context)
            ProviderConfigurationValidator(context.environment).validate()
            assertEquals("disabled", context.environment.getProperty("embedding.provider"))
            assertEquals("google-vision", context.environment.getProperty("ocr.provider"))
            assertEquals("gemini", context.environment.getProperty("statement.provider"))
            assertEquals("gemini", context.environment.getProperty("gmail.ai-provider"))
            for (key in listOf("qwen.api-key", "anthropic.api-key", "embedding.huggingface.api-key")) {
                assertTrue(context.environment.getProperty(key).isNullOrBlank())
            }
        }
    }

    private fun syntheticEnvironment() = MockEnvironment().apply {
        setActiveProfiles("dev")
        withProperty("gemini.api-key", "unit-test-key")
        withProperty("gemini.model", "gemini-test")
        withProperty("gemini.base-url", "https://example.test")
    }

    @Test
    fun `all application profiles reject configured runtime mocks`() {
        for (profile in listOf("dev", "test", "demo", "prod", "production")) {
            for (key in listOf("ai.provider", "insight.ai-provider", "ocr.provider", "gmail.provider",
                "statement.provider", "embedding.provider")) {
                val env = syntheticEnvironment().withProperty(key, "mock").apply { setActiveProfiles(profile) }
                assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
            }
        }
    }

    @Test
    fun `email needs an HTTPS reset page in production`() {
        fun validate(resetUrl: String) = ProviderConfigurationValidator(
            syntheticEnvironment().withProperty("email.azure.endpoint", "https://mail.example.test")
                .withProperty("email.password-reset-url", resetUrl).apply { setActiveProfiles("prod") }
        ).validate()
        validate("https://app.example.test/reset-password")
        for (invalid in listOf("", "http://app.example.test/reset-password", "https://localhost/reset-password")) {
            assertThrows(IllegalArgumentException::class.java) { validate(invalid) }
        }
    }

    @Test
    fun `selected Gemini requires valid credentials URL and limits without live calls`() {
        val env = syntheticEnvironment().withProperty("gemini.api-key", "")
            .withProperty("gemini.model", "gemini-test")
            .withProperty("gemini.base-url", "https://example.test")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
        env.withProperty("gemini.api-key", "unit-test-key")
        ProviderConfigurationValidator(env).validate()
        env.withProperty("gemini.request-timeout-seconds", "0")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
        env.withProperty("gemini.request-timeout-seconds", "30").withProperty("gemini.base-url", "file:/tmp/key")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
    }
    @Test
    fun `Vertex requires dedicated settings and does not require a Developer API key`() {
        val env = syntheticEnvironment().withProperty("gemini.api-key", "").withProperty("gemini.transport", "vertex")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
        env.withProperty("vertex.project", "example-project").withProperty("vertex.location", "global")
            .withProperty("vertex.model", "gemini-test").withProperty("vertex.external-account-file", "/test/wif.json")
        ProviderConfigurationValidator(env).validate()
        env.withProperty("gemini.transport", "invalid")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
    }

    @Test
    fun `Qwen incompatible dimensions fail before first request`() {
        val env = syntheticEnvironment().withProperty("embedding.provider", "qwen")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
    }
}
