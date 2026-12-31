package com.duit.gmail

import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.stereotype.Service
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.BodyInserters
import com.duit.provider.*
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import com.fasterxml.jackson.annotation.JsonProperty

@Service
class GmailTokenEncryptionService(
    @Value("\${gmail.token-encryption-key:}") private val encodedKey: String
) {
    private val secureRandom = SecureRandom()

    fun encrypt(plaintext: String): String {
        val iv = ByteArray(12).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(
            ByteBuffer.allocate(iv.size + ciphertext.size).put(iv).put(ciphertext).array()
        )
    }

    fun decrypt(payload: String): String {
        val bytes = try {
            Base64.getDecoder().decode(payload)
        } catch (error: IllegalArgumentException) {
            throw GmailConnectionException("Stored Gmail token is invalid", error)
        }
        if (bytes.size <= 12) throw GmailConnectionException("Stored Gmail token is invalid")
        val iv = bytes.copyOfRange(0, 12)
        val ciphertext = bytes.copyOfRange(12, bytes.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        } catch (error: Exception) {
            throw GmailConnectionException("Stored Gmail token could not be decrypted", error)
        }
    }

    private fun key(): SecretKeySpec {
        val decoded = try {
            Base64.getDecoder().decode(encodedKey)
        } catch (error: IllegalArgumentException) {
            throw GmailConnectionException("GMAIL_TOKEN_ENCRYPTION_KEY must be base64 encoded", error)
        }
        if (decoded.size != 32) {
            throw GmailConnectionException("GMAIL_TOKEN_ENCRYPTION_KEY must decode to exactly 32 bytes")
        }
        return SecretKeySpec(decoded, "AES")
    }
}

@Service
class GmailOAuthStateService(
    private val redisTemplate: ReactiveStringRedisTemplate
) {
    fun create(userId: UUID): Mono<String> {
        val state = UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")
        return redisTemplate.opsForValue()
            .set(key(state), userId.toString(), Duration.ofMinutes(10))
            .flatMap { stored ->
                if (stored) Mono.just(state)
                else Mono.error(GmailConnectionException("Unable to create Gmail OAuth state"))
            }
    }

    fun consume(state: String): Mono<UUID> =
        redisTemplate.opsForValue()
            .getAndDelete(key(state))
            .switchIfEmpty(Mono.error(GmailConnectionException("Gmail OAuth state is invalid or expired")))
            .map { value ->
                try {
                    UUID.fromString(value)
                } catch (error: IllegalArgumentException) {
                    throw GmailConnectionException("Gmail OAuth state is invalid", error)
                }
            }

    private fun key(state: String) = "gmail:oauth-state:$state"
}

@Service
class GoogleGmailOAuthClient(
    @Value("\${gmail.client-id:}") private val clientId: String,
    @Value("\${gmail.client-secret:}") private val clientSecret: String,
    @Value("\${gmail.redirect-uri}") private val redirectUri: String,
    @Value("\${gmail.oauth-base-url:https://oauth2.googleapis.com}") private val oauthBaseUrl: String = "https://oauth2.googleapis.com",
    @Value("\${gmail.api-base-url:https://gmail.googleapis.com}") private val apiBaseUrl: String = "https://gmail.googleapis.com"
) {
    private val webClient = ProviderHttp.client(retry = false, seconds = 15)
    private val revocationClient = ProviderHttp.client(retry = false, seconds = 5, rawErrors = true)

    fun authorizationUrl(state: String): String {
        requireConfigured()
        return UriComponentsBuilder
            .fromUriString("https://accounts.google.com/o/oauth2/v2/auth")
            .queryParam("client_id", clientId)
            .queryParam("redirect_uri", redirectUri)
            .queryParam("response_type", "code")
            .queryParam("scope", GMAIL_READONLY_SCOPE)
            .queryParam("access_type", "offline")
            .queryParam("prompt", "consent")
            .queryParam("include_granted_scopes", "false")
            .queryParam("state", state)
            .build()
            .encode()
            .toUriString()
    }

    fun exchangeCode(code: String): Mono<GoogleTokenResponse> {
        requireConfigured()
        val form = LinkedMultiValueMap<String, String>().apply {
            add("client_id", clientId)
            add("client_secret", clientSecret)
            add("code", code)
            add("grant_type", "authorization_code")
            add("redirect_uri", redirectUri)
        }
        return webClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/token")
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(GoogleTokenResponse::class.java)
            .providerCall(15)
            .map { token ->
                if (token.accessToken.isBlank()) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
                token
            }
            .onErrorMap { error ->
                if (error is ProviderFailure && (error.reason == ProviderFailureReason.REAUTH_REQUIRED || error.status == 400)) {
                    GmailConnectionException("Reconnect Gmail to restore access")
                } else providerError(error)
            }
    }

    fun refreshAccessToken(refreshToken: String): Mono<String> {
        requireConfigured()
        val form = LinkedMultiValueMap<String, String>().apply {
            add("client_id", clientId)
            add("client_secret", clientSecret)
            add("refresh_token", refreshToken)
            add("grant_type", "refresh_token")
        }
        return webClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/token")
            .body(BodyInserters.fromFormData(form))
            .retrieve()
            .bodyToMono(GoogleTokenResponse::class.java)
            .providerCall(15)
            .map { token ->
                if (token.accessToken.isBlank()) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
                token
            }
            .map { it.accessToken.takeIf(String::isNotBlank) ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
            .onErrorMap { error ->
                // 400 is invalid_grant. 401 is invalid_client: Duit's own secret is wrong, so the token is kept.
                if (error is ProviderFailure && error.status == 400) GmailReconnectException()
                else if (error is ProviderFailure && error.reason == ProviderFailureReason.REAUTH_REQUIRED) {
                    GmailConnectionException("Reconnect Gmail to restore access")
                } else providerError(error)
            }
    }

    fun providerEmail(accessToken: String): Mono<String> =
        webClient.get()
            .uri("${apiBaseUrl.trimEnd('/')}/gmail/v1/users/me/profile")
            .headers { it.setBearerAuth(accessToken) }
            .retrieve()
            .bodyToMono(GmailProfileResponse::class.java)
            .providerCall(15)
            .map { it.emailAddress.takeIf { email -> email.isNotBlank() && email.length <= 320 } ?: throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
            .onErrorMap { error ->
                if (error is ProviderFailure && (error.reason == ProviderFailureReason.REAUTH_REQUIRED || error.status == 400)) {
                    GmailConnectionException("Reconnect Gmail to restore access")
                } else providerError(error)
            }

    fun revoke(refreshToken: String): Mono<Void> {
        val form = LinkedMultiValueMap<String, String>().apply { add("token", refreshToken) }
        return revocationClient.post()
            .uri("${oauthBaseUrl.trimEnd('/')}/revoke")
            .body(BodyInserters.fromFormData(form))
            .exchangeToMono { response ->
                if (response.statusCode().is2xxSuccessful) {
                    response.releaseBody()
                } else {
                    response.releaseBody().then(Mono.error(GmailProviderNon2xxException()))
                }
            }
    }

    private fun requireConfigured() {
        if (clientId.isBlank() || clientSecret.isBlank()) {
            throw GmailConnectionException("Google Gmail OAuth client is not configured")
        }
    }
}

data class GoogleTokenResponse(
    @JsonProperty("access_token") val accessToken: String,
    @JsonProperty("refresh_token") val refreshToken: String? = null,
    val scope: String? = null
)

data class GmailProfileResponse(
    @JsonProperty("emailAddress") val emailAddress: String
)
