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

    private fun mockEnvironment(profile: String) = MockEnvironment().apply {
        setActiveProfiles(profile)
        withProperty("ai.provider", "mock"); withProperty("insight.ai-provider", "mock")
        withProperty("ocr.provider", "mock"); withProperty("gmail.provider", "mock")
        withProperty("statement.provider", "mock"); withProperty("embedding.provider", "mock")
    }
    @Test
    fun `production rejects financial mocks but dev test and demo remain usable`() {
        for (profile in listOf("dev", "test", "demo")) ProviderConfigurationValidator(mockEnvironment(profile)).validate()
        for (profile in listOf("prod", "production")) {
            assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(mockEnvironment(profile)).validate() }
        }
    }
    @Test
    fun `production cannot bypass guard by adding demo profile`() {
        val env = mockEnvironment("prod").apply { setActiveProfiles("prod", "demo") }
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
    }
    @Test
    fun `selected Gemini requires valid credentials URL and limits without live calls`() {
        val env = mockEnvironment("dev").withProperty("ai.provider", "gemini")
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
    fun `Qwen incompatible dimensions fail before first request`() {
        val env = mockEnvironment("dev").withProperty("embedding.provider", "qwen")
        assertThrows(IllegalArgumentException::class.java) { ProviderConfigurationValidator(env).validate() }
    }
}
