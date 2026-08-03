package com.duit.gmail

import com.duit.privacy.AccountExternalCredentialCleaner
import com.duit.privacy.PrivacyProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClientRequestException
import reactor.core.publisher.Mono
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

enum class GmailRevocationOutcome {
    SUCCESS,
    NOT_APPLICABLE,
    TIMEOUT,
    TRANSPORT,
    PROVIDER_NON_2XX,
    CANCELLATION,
    CREDENTIAL_UNAVAILABLE
}

@Component
class GmailPrivacyMetrics(
    private val registry: MeterRegistry
) {
    fun revocation(outcome: GmailRevocationOutcome) {
        registry.counter(
            "duit_gmail_revocation_total",
            "outcome",
            outcome.name.lowercase()
        ).increment()
    }

    fun localPersistence(outcome: String) {
        registry.counter(
            "duit_gmail_disconnect_local_total",
            "outcome",
            outcome
        ).increment()
    }
}

@Component
class GmailProviderRevocationService(
    private val oauthClient: GoogleGmailOAuthClient,
    private val encryptionService: GmailTokenEncryptionService,
    private val properties: PrivacyProperties,
    private val metrics: GmailPrivacyMetrics
) : AccountExternalCredentialCleaner {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun revokeEncrypted(encryptedRefreshToken: String?): Mono<GmailRevocationOutcome> {
        if (encryptedRefreshToken == null) {
            return outcome(GmailRevocationOutcome.NOT_APPLICABLE)
        }
        val refreshToken = try {
            encryptionService.decrypt(encryptedRefreshToken)
        } catch (_: GmailConnectionException) {
            return outcome(GmailRevocationOutcome.CREDENTIAL_UNAVAILABLE)
        }
        return oauthClient.revoke(refreshToken)
            .timeout(properties.gmailRevocationTimeout)
            .doOnCancel { recordOutcome(GmailRevocationOutcome.CANCELLATION) }
            .thenReturn(GmailRevocationOutcome.SUCCESS)
            .onErrorResume(TimeoutException::class.java) {
                Mono.just(GmailRevocationOutcome.TIMEOUT)
            }
            .onErrorResume(WebClientRequestException::class.java) {
                Mono.just(GmailRevocationOutcome.TRANSPORT)
            }
            .onErrorResume(GmailProviderNon2xxException::class.java) {
                Mono.just(GmailRevocationOutcome.PROVIDER_NON_2XX)
            }
            .onErrorResume(CancellationException::class.java) {
                Mono.just(GmailRevocationOutcome.CANCELLATION)
            }
            .flatMap(::outcome)
    }

    override fun revokeGmailCredential(encryptedRefreshToken: String?): Mono<Void> =
        revokeEncrypted(encryptedRefreshToken).then()

    private fun outcome(value: GmailRevocationOutcome): Mono<GmailRevocationOutcome> {
        recordOutcome(value)
        return Mono.just(value)
    }

    private fun recordOutcome(value: GmailRevocationOutcome) {
        metrics.revocation(value)
        if (value !in setOf(GmailRevocationOutcome.SUCCESS, GmailRevocationOutcome.NOT_APPLICABLE)) {
            logger.warn("gmail provider revocation did not complete reason={}", value.name.lowercase())
        }
    }
}
