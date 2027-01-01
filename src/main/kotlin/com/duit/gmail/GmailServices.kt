package com.duit.gmail

import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.transaction.TransactionService
import kotlinx.coroutines.reactor.mono
import org.springframework.stereotype.Service
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.provider.operationDeadline
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID
import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.privacy.DeletionGuard

@Service
class GmailConnectionService(
    private val repository: GmailRepository,
    private val providerService: GmailMessageProviderService,
    private val stateService: GmailOAuthStateService,
    private val oauthClient: GoogleGmailOAuthClient,
    private val encryptionService: GmailTokenEncryptionService,
    private val revocationService: GmailProviderRevocationService,
    private val transactionalOperator: TransactionalOperator,
    private val privacyMetrics: GmailPrivacyMetrics,
    private val deletionGuard: DeletionGuard,
    private val consents: ConsentService
) {
    fun status(userId: UUID): Mono<GmailStatusResponse> =
        repository.findConnection(userId)
            .map { connection ->
                val connected = providerService.providerName == "google" &&
                    connection.status == GmailConnectionStatus.connected && connection.encryptedRefreshToken != null
                GmailStatusResponse(
                    connected = connected,
                    needsReconnect = connection.status == GmailConnectionStatus.connected &&
                        connection.encryptedRefreshToken == null,
                    provider = providerService.providerName,
                    providerEmail = connection.providerEmail.takeIf { connected },
                    scopes = connection.scopes.split(" ").filter { it.isNotBlank() }.takeIf { connected }
                        ?: emptyList(),
                    connectedAt = connection.connectedAt.takeIf { connected }
                )
            }
            .defaultIfEmpty(
                GmailStatusResponse(
                    connected = false,
                    needsReconnect = false,
                    provider = providerService.providerName,
                    providerEmail = null,
                    scopes = emptyList(),
                    connectedAt = null
                )
            )

    fun connect(userId: UUID): Mono<GmailConnectResponse> =
        deletionGuard.ensureActive(userId).then(consents.require(userId, ConsentPurpose.gmail_import)).then(Mono.defer {
            if (providerService.providerName != "google") {
                return@defer Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
            }
            stateService.create(userId).map { state ->
                GmailConnectResponse(connected = false, authorizationUrl = oauthClient.authorizationUrl(state))
            }
        })

    fun completeGoogleConnection(code: String, state: String): Mono<Void> {
        if (providerService.providerName != "google") {
            return Mono.error(GmailConnectionException("Google Gmail provider is not enabled"))
        }
        return stateService.consume(state)
            .flatMap { userId ->
                deletionGuard.ensureActive(userId)
                    .then(consents.require(userId, ConsentPurpose.gmail_import))
                    .then(oauthClient.exchangeCode(code))
                    .flatMap tokens@{ tokens ->
                        val refreshToken = tokens.refreshToken
                            ?: return@tokens Mono.error<GmailConnection>(
                                GmailConnectionException(
                                    "Google did not return a refresh token; remove Duit access and reconnect"
                                )
                            )
                        val scopes = tokens.scope.orEmpty()
                        if (!scopes.split(" ").contains(GMAIL_READONLY_SCOPE)) {
                            return@tokens Mono.error<GmailConnection>(
                                GmailConnectionException("Google did not grant the Gmail read-only scope")
                            )
                        }
                        oauthClient.providerEmail(tokens.accessToken)
                            .flatMap { email ->
                                repository.saveConnection(
                                    userId = userId,
                                    providerEmail = email,
                                    encryptedRefreshToken = encryptionService.encrypt(refreshToken),
                                    scopes = GMAIL_READONLY_SCOPE
                                )
                            }
                    }
            }
            .then()
    }

    fun disconnect(
        userId: UUID,
        request: GmailDisconnectRequest
    ): Mono<GmailDisconnectResponse> =
        deletionGuard.ensureActive(userId)
            .then(consents.withdraw(userId, ConsentPurpose.gmail_import))
            .then(repository.findConnection(userId))
            .flatMap { connection ->
                val revoke = if (
                    providerService.providerName == "google" &&
                    connection.encryptedRefreshToken != null
                ) {
                    Mono.defer {
                        revocationService.revokeEncrypted(connection.encryptedRefreshToken)
                    }
                } else {
                    Mono.just(GmailRevocationOutcome.NOT_APPLICABLE)
                }
                persistDisconnect(userId, request.deleteExtractions)
                    .then(revoke)
                    .thenReturn(true)
            }
            .switchIfEmpty(
                Mono.defer { persistDisconnect(userId, request.deleteExtractions).thenReturn(true) }
            )
            .thenReturn(GmailDisconnectResponse(disconnected = true))

    private fun persistDisconnect(userId: UUID, deleteExtractions: Boolean): Mono<Void> {
        val erase = if (deleteExtractions) {
            repository.tombstoneExtractions(userId)
                .then(repository.deleteExtractions(userId))
                .then()
        } else Mono.empty()
        val work = repository.findConnectionForUpdate(userId)
            .then(erase)
            .then(repository.disconnect(userId))
        return transactionalOperator.transactional(work)
            .doOnSuccess { privacyMetrics.localPersistence("success") }
            .onErrorMap { error ->
                privacyMetrics.localPersistence("failure")
                GmailLocalPersistenceException(error)
            }
    }
}

private enum class SyncOutcome { CREATED, DUPLICATE, IGNORED }

@Service
class GmailSyncService(
    private val repository: GmailRepository,
    private val messageProviderService: GmailMessageProviderService,
    private val parsingService: EmailReceiptParsingService,
    private val categoryResolutionService: MerchantCategoryResolutionService,
    private val persistenceService: GmailExtractionPersistenceService,
    private val deletionGuard: DeletionGuard,
    private val consents: ConsentService
) {
    fun sync(userId: UUID): Mono<GmailSyncResponse> {
        if (messageProviderService.providerName != "google") {
            return Mono.error(ProviderFailure(ProviderFailureReason.CONFIGURATION))
        }
        return deletionGuard.ensureActive(userId)
            .then(consents.require(userId, ConsentPurpose.gmail_import))
            .then(repository.findConnection(userId))
            .filter { it.status == GmailConnectionStatus.connected && it.encryptedRefreshToken != null }
            .switchIfEmpty(Mono.error(GmailConnectionException("Connect Gmail before syncing")))
            .flatMapMany { connection ->
                messageProviderService.messages(connection).onErrorResume(GmailReconnectException::class.java) { ended ->
                    repository.forgetEndedToken(userId, requireNotNull(connection.encryptedRefreshToken))
                        .then(Mono.error(ended))
                }
            }
            .concatMap { message ->
                repository.messageExists(userId, message.messageId)
                    .flatMap { exists ->
                        if (exists) {
                            Mono.just(SyncOutcome.DUPLICATE)
                        } else {
                            // Checked per email, so stopping halfway through a sync stops the rest.
                            consents.require(userId, ConsentPurpose.gmail_import).then(parsingService.parse(message))
                                .flatMap { parsed ->
                                    mono {
                                        categoryResolutionService.resolveByMerchantName(
                                            userId,
                                            parsed.merchantName,
                                            SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
                                        )
                                    }
                                        .flatMap { categorisation ->
                                            deletionGuard.ensureActive(userId).then(persistenceService.persistIfConnected(
                                                userId,
                                                message,
                                                parsed,
                                                categorisation.categoryId,
                                                categorisation.confidence?.name
                                            ))
                                        }
                                }
                                .map { created ->
                                    if (created) SyncOutcome.CREATED else SyncOutcome.DUPLICATE
                                }
                                .onErrorResume(GmailValidationException::class.java) {
                                    Mono.just(SyncOutcome.IGNORED)
                                }
                                // One email the reader can't make sense of is skipped; a provider that is
                                // down or out of quota still stops the check, keeping what was saved.
                                .onErrorResume({ it is ProviderFailure && it.reason == ProviderFailureReason.INVALID_RESPONSE }) {
                                    Mono.just(SyncOutcome.IGNORED)
                                }
                        }
                    }
            }
            .collectList()
            .map { outcomes ->
                GmailSyncResponse(
                    discoveredCount = outcomes.size,
                    createdCount = outcomes.count { it == SyncOutcome.CREATED },
                    duplicateCount = outcomes.count { it == SyncOutcome.DUPLICATE },
                    ignoredCount = outcomes.count { it == SyncOutcome.IGNORED }
                )
            }
            .operationDeadline(240)
            .onErrorMap(java.util.concurrent.TimeoutException::class.java) {
                com.duit.provider.ProviderFailure(com.duit.provider.ProviderFailureReason.TIMEOUT)
            }
    }
}

@Service
class GmailExtractionService(
    private val repository: GmailRepository,
    private val transactionService: TransactionService,
    private val deletionGuard: DeletionGuard
) {

    fun list(
        userId: UUID,
        status: EmailExtractionStatus
    ): Flux<EmailExtractionResponse> =
        repository.findExtractions(userId, status).map { it.toResponse() }

    @Transactional
    fun confirm(
        userId: UUID,
        extractionId: UUID,
        request: ConfirmEmailExtractionRequest
    ): Mono<EmailExtractionResponse> =
        deletionGuard.ensureActive(userId).then(repository.findExtractionForUpdate(userId, extractionId))
            .switchIfEmpty(Mono.error(GmailExtractionNotFoundException("Email extraction not found")))
            .flatMap { extraction ->
                when (extraction.status) {
                    EmailExtractionStatus.confirmed -> Mono.just(extraction.toResponse())
                    EmailExtractionStatus.skipped,
                    EmailExtractionStatus.transaction_deleted -> Mono.error(
                        GmailExtractionConflictException("Skipped email extraction cannot be confirmed")
                    )
                    EmailExtractionStatus.pending -> {
                        val categoryId = request.categoryId
                            ?: extraction.suggestedCategoryId.takeIf {
                                extraction.categorisationConfidence == "HIGH"
                            }
                        mono {
                            transactionService.createImportedTransaction(
                                userId = userId,
                                amount = extraction.amount,
                                merchantName = extraction.merchantName,
                                categoryId = categoryId,
                                description = "${extraction.sender}: ${extraction.subject}".take(500),
                                occurredAt = extraction.occurredAt,
                                source = "gmail",
                                rememberMerchantCategory = request.rememberMerchantCategory,
                                preferenceSource = UserMerchantCategoryPreferenceSource.GMAIL_REVIEW,
                                currency = extraction.currency,
                                fxRate = request.fxRate
                            )
                        }.flatMap { transaction ->
                            repository.markConfirmed(
                                userId,
                                extraction.id,
                                transaction.id,
                                transaction.occurredAt
                            )
                                .thenReturn(
                                    extraction.copy(
                                        status = EmailExtractionStatus.confirmed,
                                        transactionId = transaction.id,
                                        transactionOccurredAt = transaction.occurredAt
                                    ).toResponse()
                                )
                        }
                    }
                }
            }

    @Transactional
    fun skip(userId: UUID, extractionId: UUID): Mono<EmailExtractionResponse> =
        deletionGuard.ensureActive(userId).then(repository.findExtractionForUpdate(userId, extractionId))
            .switchIfEmpty(Mono.error(GmailExtractionNotFoundException("Email extraction not found")))
            .flatMap { extraction ->
                when (extraction.status) {
                    EmailExtractionStatus.pending ->
                        repository.markSkipped(userId, extractionId).map { it.toResponse() }
                    else -> Mono.just(extraction.toResponse())
                }
            }
}
