package com.duit.contract

import com.duit.DuitApplication
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.web.reactive.function.client.WebClient
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

fun main(args: Array<String>) {
    val output = args.firstOrNull()?.let(Path::of)
        ?: Path.of("build/openapi/openapi.json")
    Files.createDirectories(output.parent)
    System.setProperty("server.port", "0")

    val context = SpringApplicationBuilder(DuitApplication::class.java)
        .properties(
            "spring.profiles.active=test",
            "spring.main.banner-mode=off"
        )
        .run()

    try {
        val port = context.environment.getRequiredProperty("local.server.port")
        val raw = WebClient.create("http://127.0.0.1:$port")
            .get()
            .uri("/v3/api-docs")
            .retrieve()
            .bodyToMono(String::class.java)
            .block(Duration.ofSeconds(30))
            ?: error("OpenAPI document was empty")

        val mapper = ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT)
        val sorted = sort(mapper, mapper.readTree(raw))
        Files.writeString(output, mapper.writeValueAsString(sorted) + "\n")
    } finally {
        context.closeQuietly()
    }
}

private fun sort(mapper: ObjectMapper, node: JsonNode): JsonNode =
    when {
        node.isObject -> {
            val sortedObject: ObjectNode = mapper.createObjectNode()
            node.fields().asSequence()
                .sortedBy { it.key }
                .forEach { (key, value) -> sortedObject.set<JsonNode>(key, sort(mapper, value)) }
            sortedObject
        }
        node.isArray -> {
            val sortedArray: ArrayNode = mapper.createArrayNode()
            node.forEach { sortedArray.add(sort(mapper, it)) }
            sortedArray
        }
        else -> node
    }

private fun ConfigurableApplicationContext.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
        // Export is already complete; shutdown failures should not rewrite the generated contract.
    }
}
