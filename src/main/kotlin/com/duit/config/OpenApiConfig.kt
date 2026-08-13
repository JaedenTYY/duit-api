package com.duit.config

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.responses.ApiResponse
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
            "/guest/bills/{shareToken}/items",
            "post",
            "400" to "Malformed request or validation failed",
            "404" to "Bill or participant not found",
            "409" to "Bill version is stale or a settled participant would change",
            "410" to "Bill is expired or closed"
        )
        add(
            "/bills/{id}/mark-paid",
            "post",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Bill, participant, or profile not found",
            "409" to "Bill version is stale, reconciliation is required, or paid allocation conflicts",
            "410" to "Bill is closed"
        )
        add(
            "/bills/{id}/payment-qr-profile",
            "patch",
            "400" to "Malformed request or validation failed",
            "401" to "Authentication required",
            "404" to "Bill or payment QR profile not found",
            "409" to "Bill version is stale or reconciliation is required",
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
            "/gmail/sync" to "post",
            "/insights/generate" to "post",
            "/privacy/export" to "post",
            "/privacy/delete-account" to "post"
        ).forEach { (path, method) ->
            operation(path, method)?.responses?.addApiResponse("429", apiErrorResponse("Rate limit exceeded"))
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
}
