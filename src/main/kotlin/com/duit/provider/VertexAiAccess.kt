package com.duit.provider

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.OAuth2Credentials
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@Component
@ConditionalOnProperty(name = ["gemini.transport"], havingValue = "vertex")
class VertexAiAccess(
    @Value("\${vertex.project:}") project: String,
    @Value("\${vertex.location:}") location: String,
    @Value("\${vertex.model:}") val model: String,
    @Value("\${vertex.external-account-file:}") credentialFile: String,
    objectMapper: ObjectMapper
) {
    final val baseUrl: String
    final val path: String
    private val credentials: GoogleCredentials

    init {
        require(project.matches(Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]|[0-9]{6,20}"))) { "VERTEX_PROJECT is invalid" }
        require(location == "global" || location.matches(Regex("[a-z]+(?:-[a-z]+)+[0-9]+"))) {
            "VERTEX_LOCATION is invalid"
        }
        require(model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}"))) { "VERTEX_MODEL is invalid" }
        baseUrl = if (location == "global") "https://aiplatform.googleapis.com"
            else "https://$location-aiplatform.googleapis.com"
        path = "/v1/projects/$project/locations/$location/publishers/google/models/$model:generateContent"
        credentials = loadVertexCredentials(credentialFile, objectMapper)
    }

    fun token(): Mono<String> = refreshedVertexToken(credentials)
}

internal const val VERTEX_SUBJECT_FILE = "/run/secrets/vertex-subject/azure.jwt"

internal fun loadVertexCredentials(filename: String, mapper: ObjectMapper): GoogleCredentials {
    return try {
        val path = Path.of(filename)
        require(path.isAbsolute && Files.isRegularFile(path))
        val bytes = Files.newInputStream(path).use { it.readNBytes(16385) }
        require(bytes.size in 1..16384)
        val config = mapper.readerFor(JsonNode::class.java)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readValue<JsonNode>(bytes)
        val allowed = setOf("type", "audience", "subject_token_type", "token_url", "token_info_url", "credential_source",
            "service_account_impersonation_url", "service_account_impersonation", "universe_domain")
        require(config.isObject && config.fieldNames().asSequence().all { it in allowed })
        require(config.path("type").asText() == "external_account")
        require(config.path("subject_token_type").asText() == "urn:ietf:params:oauth:token-type:jwt")
        require(config.path("audience").asText().matches(Regex(
            "//iam\\.googleapis\\.com/projects/[0-9]+/locations/global/workloadIdentityPools/[a-z0-9-]+/providers/[a-z0-9-]+"
        )))
        require(config.path("token_url").asText() == "https://sts.googleapis.com/v1/token")
        val introspection = config.path("token_info_url")
        require(introspection.isMissingNode || introspection.asText() == "https://sts.googleapis.com/v1/introspect")
        require(config.path("universe_domain").asText("googleapis.com") == "googleapis.com")
        val source = config.path("credential_source")
        require(source.isObject && source.fieldNames().asSequence().all { it in setOf("file", "format") })
        require(source.path("file").asText() == VERTEX_SUBJECT_FILE)
        val format = source.path("format")
        require(format.isMissingNode || (format.isObject && format.size() == 1 && format.path("type").asText() == "text"))
        val impersonation = config.path("service_account_impersonation_url")
        require(impersonation.isMissingNode || impersonation.asText().matches(Regex(
            "https://iamcredentials\\.googleapis\\.com/v1/projects/-/serviceAccounts/[A-Za-z0-9@._-]+:generateAccessToken"
        )))
        GoogleCredentials.fromStream(bytes.inputStream()).createScoped("https://www.googleapis.com/auth/cloud-platform")
    } catch (_: Exception) {
        throw IllegalArgumentException("VERTEX_EXTERNAL_ACCOUNT_FILE is not an approved external-account configuration")
    }
}

internal fun refreshedVertexToken(credentials: OAuth2Credentials): Mono<String> = Mono.fromCallable {
    credentials.refreshIfExpired()
    val token = credentials.accessToken?.tokenValue
    if (token.isNullOrBlank() || token.any { it.isWhitespace() }) throw ProviderFailure(ProviderFailureReason.REAUTH_REQUIRED)
    token
}.subscribeOn(Schedulers.boundedElastic())
    .timeout(Duration.ofSeconds(8))
    .onErrorMap { error ->
        when (error) {
            is java.util.concurrent.TimeoutException -> ProviderFailure(ProviderFailureReason.TIMEOUT)
            is ProviderFailure, is java.util.concurrent.CancellationException -> error
            else -> ProviderFailure(ProviderFailureReason.REAUTH_REQUIRED)
        }
    }
