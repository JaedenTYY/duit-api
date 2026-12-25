package com.duit.config

import com.duit.merchant.MerchantCanonicalizer
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.info.Contact
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.info.License
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class OpenApiConfig {

    @Bean
    fun customOpenAPI(): OpenAPI {
        val securitySchemeName = "bearerAuth"

        return OpenAPI()
            .info(
                Info()
                    .title("Duit API")
                    .version("0.1.0")
                    .description("Backend API for Duit, an AI-powered personal finance and receipt-based bill splitting app.")
                    .contact(Contact().name("Duit FYP"))
                    .license(License().name("Academic FYP"))
            )
            .servers(listOf(Server().url("http://localhost:8080").description("Local development")))
            .addSecurityItem(SecurityRequirement().addList(securitySchemeName))
            .components(
                Components().addSecuritySchemes(
                    securitySchemeName,
                    SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                )
            )
    }

    @Bean
    fun apiContractResponses(): OpenApiCustomizer = OpenApiCustomizer { openApi ->
        // Framework 7 renamed these reason phrases; keep the published descriptions stable.
        val previousReasonPhrases = mapOf(
            "Content Too Large" to "Payload Too Large",
            "Unprocessable Content" to "Unprocessable Entity"
        )
        openApi.paths.values.flatMap { it.readOperations() }
            .flatMap { it.responses.values }
            .forEach { response ->
                previousReasonPhrases[response.description]?.let { response.description = it }
            }

        fun operation(path: String, method: String) =
            openApi.paths[path]?.readOperationsMap()?.entries
                ?.firstOrNull { it.key.name.equals(method, ignoreCase = true) }
                ?.value

        fun add(path: String, method: String, vararg responses: Pair<String, String>) {
            val operation = operation(path, method) ?: return
            responses.forEach { (status, description) ->
                operation.responses.addApiResponse(status, apiErrorResponse(description))
            }
        }

        fun addResponse(path: String, method: String, status: String, response: ApiResponse) {
            operation(path, method)?.responses?.addApiResponse(status, response)
        }

        fun setQueryBounds(path: String, method: String, name: String, minLength: Int, maxLength: Int) {
            val parameter = operation(path, method)?.parameters?.firstOrNull {
                it.`in` == "query" && it.name == name
            } ?: return
            parameter.required = true
            parameter.schema = (parameter.schema ?: Schema<Any>())
                .minLength(minLength)
                .maxLength(maxLength)
        }

        setQueryBounds(
            "/merchants/search",
            "get",
            "q",
            minLength = 1,
            maxLength = MerchantCanonicalizer.MAX_MERCHANT_NAME_LENGTH
        )
        setQueryBounds(
            "/merchants/categorise",
            "get",
            "name",
            minLength = 1,
            maxLength = MerchantCanonicalizer.MAX_MERCHANT_NAME_LENGTH
        )

        add(
            "/transactions",
            "post",
            "400" to "Malformed request or invalid Idempotency-Key syntax",
            "401" to "Authentication required",
            "409" to "Idempotency conflict or in-progress transaction creation",
            "422" to "Financial or transaction domain validation failed",
            "429" to "Rate limit exceeded",
            "503" to "Temporary infrastructure failure"
        )
        addResponse(
            "/transactions",
            "post",
            "409",
            apiErrorResponse(
                "Idempotency conflict or in-progress transaction creation. Retry-After is present only for ERR_IDEMPOTENCY_IN_PROGRESS_409."
            ).addHeaderObject(
                "Retry-After",
                Header()
                    .description("Whole seconds before retrying with the same Idempotency-Key when transaction creation is still in progress")
                    .schema(integerHeaderSchema(minimum = 0))
            )
        )
        add(
            "/transactions/{id}",
            "patch",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Transaction not found or access denied",
            "409" to "Transaction version is stale",
            "422" to "Financial or transaction domain validation failed"
        )
        add(
            "/transactions/{id}",
            "delete",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Transaction not found or access denied",
            "409" to "Transaction version is stale"
        )
        add(
            "/receipt/upload",
            "post",
            "400" to "Malformed multipart request",
            "401" to "Authentication required",
            "413" to "Receipt image exceeds maximum size",
            "415" to "Unsupported request media type",
            "422" to "Receipt image validation or extraction failed",
            "429" to "Rate limit exceeded",
            "503" to "OCR or AI provider temporarily unavailable"
        )
        add(
            "/statements/upload",
            "post",
            "400" to "Malformed multipart request",
            "401" to "Authentication required",
            "413" to "Statement PDF exceeds maximum size",
            "415" to "Unsupported request media type",
            "422" to "Statement PDF validation or parsing failed",
            "429" to "Rate limit exceeded",
            "503" to "Statement provider temporarily unavailable"
        )
        add(
            "/guest/bills/{shareToken}/join",
            "post",
            "400" to "Malformed request or invalid Idempotency-Key syntax",
            "404" to "Bill not found or unavailable",
            "409" to "Join Idempotency-Key was used for a different canonical request",
            "410" to "Bill is expired or closed",
            "429" to "Rate limit exceeded"
        )
        add(
            "/guest/bills/{shareToken}/picks",
            "patch",
            "400" to "Malformed request or validation failed",
            "404" to "Bill or participant not found",
            "409" to "No share of this item is left, or this person is marked as paid",
            "410" to "Bill is expired or closed",
            "429" to "Rate limit exceeded"
        )
        add(
            "/bills/{id}/mark-paid",
            "post",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Bill, participant, or profile not found",
            "409" to "The amount changed since the owner saw it, or reconciliation is required",
            "410" to "Bill is closed"
        )
        add(
            "/bills/{id}/payment-qr-profile",
            "patch",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Bill or payment QR profile not found",
            "409" to "Reconciliation is required",
            "410" to "Bill is closed"
        )
        add(
            "/receipt/confirm",
            "post",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Receipt extraction not found",
            "409" to "Receipt extraction is already terminal or source identity conflicts",
            "422" to "Financial or receipt confirmation validation failed"
        )
        add(
            "/statements/{uploadId}/confirm",
            "post",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Statement upload not found",
            "409" to "Statement upload or selected row is already terminal",
            "422" to "Statement confirmation validation failed"
        )
        add(
            "/gmail/extractions/{id}/confirm",
            "post",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Email extraction not found",
            "409" to "Email extraction is already terminal or source identity conflicts",
            "422" to "Gmail extraction confirmation validation failed"
        )
        operation("/gmail/callback", "get")?.responses =
            io.swagger.v3.oas.models.responses.ApiResponses().addApiResponse(
                "302",
                ApiResponse()
                    .description("Redirect to the frontend Gmail connection result page")
                    .addHeaderObject(
                        "Location",
                        io.swagger.v3.oas.models.headers.Header()
                            .description("Frontend completion URL")
                            .schema(Schema<Any>().type("string"))
                    )
            )

        listOf(
            "/auth/register" to "post",
            "/auth/login" to "post",
            "/auth/password-reset/request" to "post",
            "/auth/password-reset/confirm" to "post",
            "/transactions" to "post",
            "/receipt/upload" to "post",
            "/statements/upload" to "post",
            "/guest/bills/{shareToken}/join" to "post",
            "/guest/bills/{shareToken}/picks" to "patch",
            "/gmail/sync" to "post",
            "/insights/generate" to "post",
            "/privacy/export" to "post",
            "/privacy/delete-account" to "post"
        ).forEach { (path, method) ->
            operation(path, method)?.responses?.addApiResponse("429", rateLimitResponse())
        }
    }

    private fun apiErrorResponse(description: String) =
        ApiResponse()
            .description(description)
            .content(
                Content().addMediaType(
                    org.springframework.http.MediaType.APPLICATION_JSON_VALUE,
                    MediaType().schema(Schema<Any>().`$ref`("#/components/schemas/ApiError"))
                )
            )

    private fun rateLimitResponse() =
        apiErrorResponse("Rate limit exceeded")
            .addHeaderObject(
                "Retry-After",
                Header()
                    .description("Whole seconds until the request may be retried")
                    .schema(integerHeaderSchema(minimum = 0))
            )
            .addHeaderObject(
                "RateLimit-Limit",
                Header()
                    .description("Effective request limit when applicable")
                    .schema(integerHeaderSchema())
            )
            .addHeaderObject(
                "RateLimit-Remaining",
                Header()
                    .description("Remaining requests when applicable")
                    .schema(integerHeaderSchema())
            )
            .addHeaderObject(
                "RateLimit-Reset",
                Header()
                    .description("Reset time as Unix epoch seconds when applicable")
                    .schema(integerHeaderSchema())
            )

    private fun integerHeaderSchema(minimum: Int? = null): Schema<Any> =
        Schema<Any>()
            .type("integer")
            .format("int64")
            .also { schema ->
                if (minimum != null) schema.minimum = java.math.BigDecimal.valueOf(minimum.toLong())
            }
}
