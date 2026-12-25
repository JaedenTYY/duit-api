package com.duit.email

import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.provider.ProviderHttp
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.reactor.mono
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val log = LoggerFactory.getLogger(AzureEmailClient::class.java)

/** For emails nobody waits for. A failure is logged without the address or the link. */
fun inBackground(what: String, work: suspend () -> Unit) {
    // shortcut: a restart in these few seconds loses the email; use an outbox table if that ever matters.
    mono { work() }.subscribe({}, { log.warn("Could not send {}: {}", what, it.javaClass.simpleName) })
}

data class EmailMessage(val to: String, val subject: String, val plainText: String, val html: String)

/** Sends through Azure Communication Services. Email is off until the three settings are filled in. */
@Component
class AzureEmailClient(
    @Value("\${email.azure.endpoint:}") endpoint: String,
    @Value("\${email.azure.access-key:}") accessKey: String,
    @Value("\${email.azure.sender:}") private val sender: String,
    private val clock: Clock
) {
    val enabled = listOf(endpoint, accessKey, sender).let { settings ->
        require(settings.all(String::isBlank) || settings.none(String::isBlank)) {
            "email.azure.endpoint, access-key and sender must be set together"
        }
        endpoint.isNotBlank()
    }
    private val uri = if (enabled) URI.create("${endpoint.trimEnd('/')}$PATH") else null
    private val key = if (enabled) SecretKeySpec(Base64.getDecoder().decode(accessKey), HMAC) else null
    private val mapper = jacksonObjectMapper()

    // Never retried: a repeated request could send the same email twice.
    private val client = ProviderHttp.client(retry = false, seconds = 20)

    fun send(message: EmailMessage): Mono<Void> = Mono.defer {
        if (uri == null || key == null) return@defer Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
        val body = mapper.writeValueAsBytes(
            mapOf(
                "senderAddress" to sender,
                "recipients" to mapOf("to" to listOf(mapOf("address" to message.to))),
                "content" to mapOf("subject" to message.subject, "plainText" to message.plainText, "html" to message.html),
                "userEngagementTrackingDisabled" to true
            )
        )
        val date = DATE.format(clock.instant())
        val hash = BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
        val signed = "POST\n${uri.rawPath}?${uri.rawQuery}\n$date;${uri.authority};$hash"
        val signature = BASE64.encodeToString(Mac.getInstance(HMAC).apply { init(key) }.doFinal(signed.toByteArray()))
        client.post().uri(uri)
            .contentType(MediaType.APPLICATION_JSON)
            .header("x-ms-date", date)
            .header("x-ms-content-sha256", hash)
            .header("Authorization", "HMAC-SHA256 SignedHeaders=x-ms-date;host;x-ms-content-sha256&Signature=$signature")
            .bodyValue(body)
            .retrieve().toBodilessEntity().then()
    }

    private companion object {
        const val HMAC = "HmacSHA256"
        const val PATH = "/emails:send?api-version=2023-03-31"
        val BASE64: Base64.Encoder = Base64.getEncoder()

        // Not RFC_1123_DATE_TIME: that writes "7 Jan", and Azure wants "07 Jan".
        val DATE: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
    }
}
