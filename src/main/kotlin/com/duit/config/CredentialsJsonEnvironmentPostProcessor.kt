package com.duit.config

import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.boot.json.JsonParserFactory
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import java.nio.file.Files
import java.nio.file.Path

class CredentialsJsonEnvironmentPostProcessor : EnvironmentPostProcessor, Ordered {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val credentialsPath = environment.getProperty("CREDENTIALS_FILE", "credentials.json")
        val path = Path.of(credentialsPath).toAbsolutePath()

        if (!Files.isRegularFile(path)) {
            return
        }

        val content = Files.readString(path)
        if (content.isBlank()) {
            return
        }

        val parsed = JsonParserFactory.getJsonParser().parseMap(content)
        val properties = linkedMapOf<String, Any>()
        flattenJson("", parsed, properties)

        environment.propertySources.addFirst(MapPropertySource("credentialsJson", properties))
    }

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    private fun flattenJson(prefix: String, value: Any?, properties: MutableMap<String, Any>) {
        when (value) {
            is Map<*, *> -> {
                value.forEach { (key, nestedValue) ->
                    val name = key?.toString()?.takeIf { it.isNotBlank() } ?: return@forEach
                    val propertyName = if (prefix.isBlank()) name else "$prefix.$name"
                    flattenJson(propertyName, nestedValue, properties)
                }
            }
            null -> Unit
            else -> properties[prefix] = value
        }
    }
}
