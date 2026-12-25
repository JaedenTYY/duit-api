package com.duit.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("test")
class OpenApiContractIntegrationTest {
    @Autowired
    private lateinit var webClient: WebTestClient

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    private lateinit var api: JsonNode

    @BeforeEach
    fun loadOpenApi() {
        val body = webClient.get()
            .uri("/v3/api-docs")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
            .responseBody
            ?: error("OpenAPI response body is required")
        api = objectMapper.readTree(body)
    }

    @Test
    fun `production controllers are documented and demo seed is hidden`() {
        val paths = api.path("paths")

        assertThat(paths.has("/transactions")).isTrue()
        assertThat(paths.has("/receipt/upload")).isTrue()
        assertThat(paths.has("/statements/upload")).isTrue()
        assertThat(paths.has("/bills/from-receipt")).isTrue()
        assertThat(paths.has("/guest/bills/{shareToken}/join")).isTrue()
        assertThat(paths.has("/gmail/callback")).isTrue()
        assertThat(paths.has("/api/ping")).isTrue()
        assertThat(paths.has("/api/demo/seed")).isFalse()
        assertThat(paths.fieldNames().asSequence().toList())
            .noneMatch { it.contains("/test-support/") }
        assertThat(operation("/api/ping", "get").at("/responses/413/description").asText())
            .isEqualTo("Payload Too Large")
        assertThat(operation("/api/ping", "get").at("/responses/422/description").asText())
            .isEqualTo("Unprocessable Entity")
    }

    @Test
    fun `public operations clear inherited bearer security and protected operations retain it`() {
        listOf(
            "/auth/csrf" to "get",
            "/auth/register" to "post",
            "/auth/login" to "post",
            "/auth/email-confirmation/request" to "post",
            "/auth/email-confirmation/confirm" to "post",
            "/auth/refresh" to "post",
            "/auth/logout" to "post",
            "/gmail/callback" to "get",
            "/drive/callback" to "get",
            "/legal/documents/{type}" to "get",
            "/guest/bills/{shareToken}" to "get",
            "/guest/bills/{shareToken}/join" to "post",
            "/guest/bills/{shareToken}/picks" to "patch",
            "/guest/bills/{shareToken}/picks" to "get",
            "/guest/bills/{shareToken}/events" to "get",
            "/guest/bills/{shareToken}/summary" to "get",
            "/api/ping" to "get"
        ).forEach { (path, method) ->
            val operation = operation(path, method)
            assertThat(operation.has("security"))
                .describedAs("$method $path must explicitly override global security")
                .isTrue()
            assertThat(operation.path("security").isEmpty)
                .describedAs("$method $path must be public in OpenAPI")
                .isTrue()
        }

        assertThat(api.path("security").toString()).contains("bearerAuth")
        listOf(
            "/transactions" to "get",
            "/bills/{id}" to "get",
            "/access-requests" to "get",
            "/access-requests/{id}/approve" to "post",
            "/privacy/export" to "post",
            "/legal/status" to "get",
            "/legal/acceptances" to "post",
            "/privacy/consents" to "get",
            "/privacy/activity" to "get"
        ).forEach { (path, method) ->
            val operation = operation(path, method)
            val operationSecurity = operation.path("security")
            assertThat(!operation.has("security") || operationSecurity.toString().contains("bearerAuth"))
                .describedAs("$method $path must require bearer auth in OpenAPI")
                .isTrue()
        }
    }

    @Test
    fun `multipart upload operations describe required binary file parts`() {
        listOf(
            "/receipt/upload" to "post",
            "/statements/upload" to "post",
            "/bills/from-receipt" to "post"
        ).forEach { (path, method) ->
            val content = operation(path, method)
                .path("requestBody")
                .path("content")
            assertThat(content.has("multipart/form-data"))
                .describedAs("$method $path must be multipart")
                .isTrue()
            val schema = resolveRef(content.path("multipart/form-data").path("schema"))
            assertThat(schema.path("required").map(JsonNode::asText)).contains("file")
            assertThat(schema.path("properties").path("file").path("format").asText()).isEqualTo("binary")
        }
    }

    @Test
    fun `custom headers and revision fields are represented in OpenAPI`() {
        val transactionKey = assertHeader(
            path = "/transactions",
            method = "post",
            name = "Idempotency-Key",
            minLength = 1,
            maxLength = 128,
            pattern = "[A-Za-z0-9._:-]+"
        )
        assertThat(transactionKey.path("description").asText())
            .contains("24-hour")
            .doesNotContain("bill-lifetime")
        assertHeader(
            path = "/guest/bills/{shareToken}/join",
            method = "post",
            name = "Idempotency-Key",
            minLength = 1,
            maxLength = 128,
            pattern = "[A-Za-z0-9._:-]+"
        )
        assertHeader(
            path = "/guest/bills/{shareToken}/summary",
            method = "get",
            name = "X-Participant-Token",
            minLength = 1,
            maxLength = 128,
            pattern = null
        )

        assertThat(required("UpdateTransactionRequest")).contains("expectedVersion")
        assertThat(required("PickBillItemRequest")).containsExactlyInAnyOrder("participantToken", "itemId", "shares")
        // A split has no such field any more: a request names what it changes instead of the page it was based on.
        assertThat(api.toString()).doesNotContain("expectedAllocationVersion")
    }

    @Test
    fun `merchant query parameters document domain bounds`() {
        val searchQuery = queryParameter("/merchants/search", "get", "q")
        assertThat(searchQuery.path("required").asBoolean()).isTrue()
        assertThat(searchQuery.path("schema").path("minLength").asInt()).isGreaterThanOrEqualTo(1)
        assertThat(searchQuery.path("schema").path("maxLength").asInt()).isEqualTo(255)

        val categoriseName = queryParameter("/merchants/categorise", "get", "name")
        assertThat(categoriseName.path("required").asBoolean()).isTrue()
        assertThat(categoriseName.path("schema").path("minLength").asInt()).isGreaterThanOrEqualTo(1)
        assertThat(categoriseName.path("schema").path("maxLength").asInt()).isEqualTo(255)
    }

    @Test
    fun `rate-limit and transaction retry headers are documented`() {
        val rateLimit = operation("/transactions", "post")
            .path("responses")
            .path("429")
            .path("headers")

        assertThat(rateLimit.has("Retry-After")).isTrue()
        assertThat(rateLimit.has("RateLimit-Limit")).isTrue()
        assertThat(rateLimit.has("RateLimit-Remaining")).isTrue()
        assertThat(rateLimit.has("RateLimit-Reset")).isTrue()
        assertThat(rateLimit.path("Retry-After").path("schema").path("minimum").asInt()).isEqualTo(0)

        val conflict = operation("/transactions", "post")
            .path("responses")
            .path("409")
        assertThat(conflict.path("headers").has("Retry-After")).isTrue()
        assertThat(conflict.path("description").asText()).contains("ERR_IDEMPOTENCY_IN_PROGRESS_409")
    }

    @Test
    fun `authoritative money requests remain string contracts`() {
        listOf(
            "CreateTransactionRequest" to "amount",
            "CreateTransactionRequest" to "fxRate",
            "UpdateTransactionRequest" to "amount",
            "UpdateTransactionRequest" to "fxRate",
            "ConfirmExtractionRequest" to "amount",
            "ConfirmExtractionRequest" to "fxRate"
        ).forEach { (schemaName, propertyName) ->
            assertThat(schema(schemaName).path("properties").path(propertyName).path("type").asText())
                .describedAs("$schemaName.$propertyName")
                .isEqualTo("string")
        }
    }

    @Test
    fun `gmail callback and privacy export document non-json responses`() {
        val callbackResponses = operation("/gmail/callback", "get").path("responses")
        assertThat(callbackResponses.has("302")).isTrue()
        assertThat(callbackResponses.has("200")).isFalse()
        assertThat(callbackResponses.path("302").path("headers").has("Location")).isTrue()

        val exportContent = operation("/privacy/export", "post")
            .path("responses")
            .path("200")
            .path("content")
        assertThat(exportContent.has("application/zip")).isTrue()
    }

    @Test
    fun `transaction pagination and not blank metadata are explicit`() {
        val limit = operation("/transactions", "get")
            .path("parameters")
            .first { it.path("name").asText() == "limit" }
            .path("schema")

        assertThat(limit.path("default").asInt()).isEqualTo(20)
        assertThat(limit.path("minimum").asInt()).isEqualTo(1)
        assertThat(limit.path("maximum").asInt()).isEqualTo(100)

        assertThat(schema("RegisterRequest").path("properties").path("fullName").path("minLength").asInt())
            .isGreaterThanOrEqualTo(1)
        assertThat(schema("RegisterRequest").path("required").map(JsonNode::asText))
            .contains("acceptedTermsVersion", "acknowledgedPrivacyVersion")
        assertThat(schema("JoinBillRequest").path("properties").path("displayName").path("minLength").asInt())
            .isGreaterThanOrEqualTo(1)
        assertThat(schema("CreatePaymentQrProfileRequest").path("properties").path("provider").path("minLength").asInt())
            .isGreaterThanOrEqualTo(1)
        assertThat(schema("CreatePaymentQrProfileRequest").path("properties").path("displayName").path("minLength").asInt())
            .isGreaterThanOrEqualTo(1)
    }

    private fun operation(path: String, method: String): JsonNode =
        api.path("paths").path(path).path(method).also {
            check(!it.isMissingNode) { "Missing OpenAPI operation $method $path" }
        }

    private fun schema(name: String): JsonNode =
        api.path("components").path("schemas").path(name).also {
            check(!it.isMissingNode) { "Missing OpenAPI schema $name" }
        }

    private fun resolveRef(node: JsonNode): JsonNode {
        val ref = node.path("\$ref").asText(null) ?: return node
        val schemaName = ref.removePrefix("#/components/schemas/")
        return schema(schemaName)
    }

    private fun required(schemaName: String): List<String> =
        schema(schemaName).path("required").map(JsonNode::asText)

    private fun queryParameter(path: String, method: String, name: String): JsonNode =
        operation(path, method)
            .path("parameters")
            .first { it.path("name").asText() == name }

    private fun assertHeader(
        path: String,
        method: String,
        name: String,
        minLength: Int,
        maxLength: Int,
        pattern: String?
    ): JsonNode {
        val parameter = operation(path, method)
            .path("parameters")
            .first { it.path("name").asText() == name }
        assertThat(parameter.path("required").asBoolean()).isTrue()
        assertThat(parameter.path("in").asText()).isEqualTo("header")
        val schema = parameter.path("schema")
        assertThat(schema.path("minLength").asInt()).isEqualTo(minLength)
        assertThat(schema.path("maxLength").asInt()).isEqualTo(maxLength)
        if (pattern != null) assertThat(schema.path("pattern").asText()).isEqualTo(pattern)
        return parameter
    }
}
