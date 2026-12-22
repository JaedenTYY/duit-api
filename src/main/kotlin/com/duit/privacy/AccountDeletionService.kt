package com.duit.privacy

import com.duit.auth.RefreshSessionStore
import com.duit.ratelimit.RateLimitIdentityHasher
import com.duit.ratelimit.RateLimitStore
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.reactive.TransactionalOperator
import java.util.UUID

@Service
class AccountDeletionService(
    private val reauthenticationService: PrivacyReauthenticationService,
    private val markerStore: DeletionMarkerStore,
    private val deletionRepository: AccountDeletionRepository,
    private val transactionalOperator: TransactionalOperator,
    private val rateLimitStore: RateLimitStore,
    private val identityHasher: RateLimitIdentityHasher,
    private val refreshSessionStore: RefreshSessionStore,
    private val credentialCleaner: AccountExternalCredentialCleaner,
    private val properties: PrivacyProperties
) {
    suspend fun delete(
        userId: UUID,
        currentPassword: String,
        confirmationPhrase: String
    ): AccountDeletionCounts {
        if (confirmationPhrase != ACCOUNT_DELETION_CONFIRMATION) {
            throw PrivacyConfirmationException()
        }
        reauthenticationService.requirePassword(userId, currentPassword)

        val operationId = UUID.randomUUID()
        val leaseKey = identityHasher.redisIdentity(
            DELETION_LEASE_DOMAIN,
            RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString().lowercase())
        )
        val lease = try {
            rateLimitStore.acquireLease(
                leaseKey,
                1,
                properties.deletionLeaseDuration,
                operationId.toString()
            ).awaitSingle()
        } catch (error: Throwable) {
            throw PrivacyInfrastructureUnavailableException(error)
        }
        if (!lease.acquired) throw PrivacyConflictException()

        var markerCreated = false
        var databaseCommitted = false
        var primaryFailure: Throwable? = null
        try {
            if (!markerStore.create(userId, operationId).awaitSingle()) {
                throw PrivacyConflictException()
            }
            markerCreated = true
            val references = deletionRepository.references(userId).awaitSingle()
            val result = transactionalOperator.transactional(
                deletionRepository.deleteGraph(userId)
            ).awaitSingle()
            databaseCommitted = true

            try {
                refreshSessionStore.revokeAccount(userId, operationId).awaitSingle()
                credentialCleaner.revokeGmailCredential(
                    references.encryptedGmailRefreshToken
                ).awaitSingleOrNull()
                // Drive uses the same Google OAuth client and revoke endpoint as Gmail.
                references.encryptedDriveRefreshToken?.let {
                    credentialCleaner.revokeGmailCredential(it).awaitSingleOrNull()
                }
            } catch (error: Throwable) {
                throw PrivacyPostCommitException(error)
            }
            return result
        } catch (error: Throwable) {
            primaryFailure = error
            if (markerCreated && !databaseCommitted) {
                try {
                    markerStore.removeIfOwned(userId, operationId).awaitSingle()
                } catch (rollbackError: Throwable) {
                    error.addSuppressed(rollbackError)
                }
            }
            throw error
        } finally {
            try {
                rateLimitStore.releaseLease(leaseKey, operationId.toString()).awaitSingle()
            } catch (releaseError: Throwable) {
                if (primaryFailure == null) {
                    if (databaseCommitted) throw PrivacyPostCommitException(releaseError)
                    throw PrivacyInfrastructureUnavailableException(releaseError)
                }
            }
        }
    }

    companion object {
        private const val DELETION_LEASE_DOMAIN = "privacy-delete-operation"
    }
}
