package com.duit.gmail

import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.SemanticCallMode
import com.duit.merchant.UserMerchantCategoryPreferenceSource
import com.duit.transaction.TransactionService
import kotlinx.coroutines.reactor.mono
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID

@Service
class GmailConnectionService(
    private val repository: GmailRepository,
    private val providerService: GmailMessageProviderService,
    private val stateService: GmailOAuthStateService,
    private val oauthClient: GoogleGmailOAuthClient,
    private val encryptionService: GmailTokenEncryptionService
) {
    fun status(userId: UUID): Mono<GmailStatusResponse> =
        repository.findConnection(userId)
            .map { connection ->
                val connected = connection.status == GmailConnectionStatus.connected
                GmailStatusResponse(
                    connected = connected,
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
                    provider = providerService.providerName,
                    providerEmail = null,
                    scopes = emptyList(),
                    connectedAt = null
                )
            )

    fun connect(userId: UUID): Mono<GmailConnectResponse> =
        if (providerService.providerName == "mock") {
            repository.saveConnection(
                userId,
                "mock.ereceipts@gmail.com",
                null,
                GMAIL_READONLY_SCOPE
            ).map { GmailConnectResponse(connected = true, authorizationUrl = null) }
        } else {
            stateService.create(userId)
                .map { state ->
                    GmailConnectResponse(
                        connected = false,
                        authorizationUrl = oauthClient.authorizationUrl(state)
                    )
                }
        }

    fun completeGoogleConnection(code: String, state: String): Mono<Void> {
        if (providerService.providerName != "google") {
            return Mono.error(GmailConnectionException("Google Gmail provider is not enabled"))
        }
        return stateService.consume(state)
            .flatMap { userId ->
                oauthClient.exchangeCode(code)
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

    fun disconnect(userId: UUID, deleteExtractions: Boolean = false): Mono<Void> =
        repository.findConnection(userId)
            .flatMap { connection ->
                val revoke = if (
                    providerService.providerName == "google" &&
                    connection.encryptedRefreshToken != null
                ) {
                    val refreshToken = encryptionService.decrypt(connection.encryptedRefreshToken)
                    oauthClient.revoke(refreshToken).onErrorResume { error ->
                        logger.warn("Failed to revoke Gmail OAuth token for user {}", userId, error)
                        Mono.empty()
                    }
                } else {
                    Mono.empty()
                }
                revoke.then(repository.disconnect(userId))
            }
            .switchIfEmpty(repository.disconnect(userId))
            .then(
                if (deleteExtractions) {
                    // Need to inject databaseClient if I use it here, but actually I can just use a repository method.
                    // Wait, GmailRepository doesn't have deleteExtractions. I will add it or just use DatabaseClient in the service.
                    repository.deleteExtractions(userId)
                } else {
                    Mono.empty()
                }
            )
            
    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger(GmailConnectionService::class.java)
    }
}

private enum class SyncOutcome { CREATED, DUPLICATE, IGNORED }

@Service
class GmailSyncService(
    private val repository: GmailRepository,
    private val messageProviderService: GmailMessageProviderService,
    private val parsingService: EmailReceiptParsingService,
    private val categoryResolutionService: MerchantCategoryResolutionService
) {
    fun sync(userId: UUID): Mono<GmailSyncResponse> =
        repository.findConnection(userId)
            .filter { it.status == GmailConnectionStatus.connected }
            .switchIfEmpty(Mono.error(GmailConnectionException("Connect Gmail before syncing")))
            .flatMapMany { connection -> messageProviderService.messages(connection) }
            .concatMap { message ->
                repository.messageExists(userId, message.messageId)
                    .flatMap { exists ->
                        if (exists) {
                            Mono.just(SyncOutcome.DUPLICATE)
                        } else {
                            parsingService.parse(message)
                                .flatMap { parsed ->
                                    mono {
                                        categoryResolutionService.resolveByMerchantName(
                                            userId,
                                            parsed.merchantName,
                                            SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
                                        )
                                    }
                                        .flatMap { categorisation ->
                                            repository.insertExtraction(
                                                userId,
                                                message,
                                                parsed,
                                                categorisation.categoryId,
                                                categorisation.confidence?.name
                                            )
                                        }
                                }
                                .map { created ->
                                    if (created) SyncOutcome.CREATED else SyncOutcome.DUPLICATE
                                }
                                .onErrorResume(GmailValidationException::class.java) {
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
}

@Service
class GmailExtractionService(
    private val repository: GmailRepository,
    private val transactionService: TransactionService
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
        repository.findExtractionForUpdate(userId, extractionId)
            .switchIfEmpty(Mono.error(GmailExtractionNotFoundException("Email extraction not found")))
            .flatMap { extraction ->
                when (extraction.status) {
                    EmailExtractionStatus.confirmed -> Mono.just(extraction.toResponse())
                    EmailExtractionStatus.skipped -> Mono.error(
                        GmailExtractionConflictException("Skipped email extraction cannot be confirmed")
                    )
                    EmailExtractionStatus.pending -> {
                        if (extraction.currency != "MYR") {
                            return@flatMap Mono.error(
                                GmailValidationException(
                                    "Only MYR eReceipts can be imported until transaction FX rates are available"
                                )
                            )
                        }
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
                                rememberMerchantCategory = request.rememberMerchantCategory,
                                preferenceSource = UserMerchantCategoryPreferenceSource.GMAIL_REVIEW
                            )
                        }.flatMap { transaction ->
                            repository.markConfirmed(extraction.id, transaction.id)
                                .thenReturn(
                                    extraction.copy(
                                        status = EmailExtractionStatus.confirmed,
                                        transactionId = transaction.id
                                    ).toResponse()
                                )
                        }
                    }
                }
            }

    @Transactional
    fun skip(userId: UUID, extractionId: UUID): Mono<EmailExtractionResponse> =
        repository.findExtractionForUpdate(userId, extractionId)
            .switchIfEmpty(Mono.error(GmailExtractionNotFoundException("Email extraction not found")))
            .flatMap { extraction ->
                when (extraction.status) {
                    EmailExtractionStatus.pending ->
                        repository.markSkipped(userId, extractionId).map { it.toResponse() }
                    else -> Mono.just(extraction.toResponse())
                }
            }
}
