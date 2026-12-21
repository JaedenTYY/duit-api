package com.duit.privacy

import com.duit.auth.RefreshSessionStore
import com.duit.ratelimit.ConcurrencyDecision
import com.duit.ratelimit.RateLimitIdentityHasher
import com.duit.ratelimit.RateLimitStore
import com.duit.user.User
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.UUID

class AccountDeletionServiceTest {
    private val reauthentication = mockk<PrivacyReauthenticationService>()
    private val markerStore = mockk<DeletionMarkerStore>()
    private val repository = mockk<AccountDeletionRepository>()
    private val transaction = mockk<TransactionalOperator>()
    private val rateLimitStore = mockk<RateLimitStore>()
    private val identityHasher = mockk<RateLimitIdentityHasher>()
    private val refreshStore = mockk<RefreshSessionStore>()
    private val credentialCleaner = mockk<AccountExternalCredentialCleaner>()
    private val service = AccountDeletionService(
        reauthentication,
        markerStore,
        repository,
        transaction,
        rateLimitStore,
        identityHasher,
        refreshStore,
        credentialCleaner,
        PrivacyProperties()
    )

    @Test
    fun `wrong confirmation phrase fails before password verification`() {
        assertThatThrownBy {
            runBlocking { service.delete(UUID.randomUUID(), "password", "delete") }
        }.isInstanceOf(PrivacyConfirmationException::class.java)
        coVerify(exactly = 0) { reauthentication.requirePassword(any(), any()) }
    }

    @Test
    fun `successful deletion commits before revoking every indexed family`() = runBlocking {
        val userId = UUID.randomUUID()
        prepare(userId)
        every { repository.deleteGraph(userId) } returns Mono.just(COUNTS)
        every { transaction.transactional(any<Mono<AccountDeletionCounts>>()) } answers { firstArg() }
        every { refreshStore.revokeAccount(userId, any()) } returns Mono.just(3)
        every { credentialCleaner.revokeGmailCredential("encrypted") } returns Mono.empty()

        val result = service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION)

        assertThat(result).isEqualTo(COUNTS)
        coVerify(exactly = 1) { reauthentication.requirePassword(userId, "password") }
        io.mockk.verify(exactly = 1) { refreshStore.revokeAccount(userId, any()) }
        io.mockk.verify(exactly = 0) { markerStore.removeIfOwned(any(), any()) }
        io.mockk.verify(exactly = 1) { rateLimitStore.releaseLease("lease-key", any()) }
    }

    @Test
    fun `deletion also revokes Duit's Google Drive access`() = runBlocking {
        val userId = UUID.randomUUID()
        prepare(userId)
        every { repository.references(userId) } returns Mono.just(AccountDeletionReferences("encrypted", "drive-encrypted"))
        every { repository.deleteGraph(userId) } returns Mono.just(COUNTS)
        every { transaction.transactional(any<Mono<AccountDeletionCounts>>()) } answers { firstArg() }
        every { refreshStore.revokeAccount(userId, any()) } returns Mono.just(3)
        every { credentialCleaner.revokeGmailCredential(any()) } returns Mono.empty()

        service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION)

        io.mockk.verify(exactly = 1) { credentialCleaner.revokeGmailCredential("encrypted") }
        io.mockk.verify(exactly = 1) { credentialCleaner.revokeGmailCredential("drive-encrypted") }
    }

    @Test
    fun `database failure removes only the owned marker and keeps sessions intact`() {
        val userId = UUID.randomUUID()
        prepare(userId)
        val operation = mutableListOf<UUID>()
        every { markerStore.create(userId, capture(operation)) } returns Mono.just(true)
        every { repository.deleteGraph(userId) } returns Mono.error(IllegalStateException("database failed"))
        every { transaction.transactional(any<Mono<AccountDeletionCounts>>()) } answers { firstArg() }
        every { markerStore.removeIfOwned(userId, any()) } returns Mono.just(true)

        assertThatThrownBy {
            runBlocking { service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION) }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(operation).hasSize(1)
        io.mockk.verify(exactly = 1) { markerStore.removeIfOwned(userId, operation.single()) }
        io.mockk.verify(exactly = 0) { refreshStore.revokeAccount(any(), any()) }
        io.mockk.verify(exactly = 1) { rateLimitStore.releaseLease("lease-key", operation.single().toString()) }
    }

    @Test
    fun `credential reference failure removes the owned marker before any database deletion`() {
        val userId = UUID.randomUUID()
        prepare(userId)
        val operation = mutableListOf<UUID>()
        every { markerStore.create(userId, capture(operation)) } returns Mono.just(true)
        every { repository.references(userId) } returns Mono.error(IllegalStateException("reference lookup failed"))
        every { markerStore.removeIfOwned(userId, any()) } returns Mono.just(true)

        assertThatThrownBy {
            runBlocking { service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION) }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(operation).hasSize(1)
        io.mockk.verify(exactly = 1) { markerStore.removeIfOwned(userId, operation.single()) }
        io.mockk.verify(exactly = 0) { repository.deleteGraph(any()) }
        io.mockk.verify(exactly = 0) { refreshStore.revokeAccount(any(), any()) }
    }

    @Test
    fun `concurrent second deletion is rejected without replacing the active marker`() {
        val userId = UUID.randomUUID()
        prepare(userId)
        every { markerStore.create(userId, any()) } returns Mono.just(false)

        assertThatThrownBy {
            runBlocking { service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION) }
        }.isInstanceOf(PrivacyConflictException::class.java)

        io.mockk.verify(exactly = 0) { repository.references(any()) }
        io.mockk.verify(exactly = 0) { markerStore.removeIfOwned(any(), any()) }
        io.mockk.verify(exactly = 1) { rateLimitStore.releaseLease("lease-key", any()) }
    }

    @Test
    fun `unexpected provider programming defect is not swallowed after local deletion`() {
        val userId = UUID.randomUUID()
        prepare(userId)
        every { repository.deleteGraph(userId) } returns Mono.just(COUNTS)
        every { transaction.transactional(any<Mono<AccountDeletionCounts>>()) } answers { firstArg() }
        every { refreshStore.revokeAccount(userId, any()) } returns Mono.just(1)
        every { credentialCleaner.revokeGmailCredential("encrypted") } returns
            Mono.error(IllegalStateException("programming defect"))

        assertThatThrownBy {
            runBlocking { service.delete(userId, "password", ACCOUNT_DELETION_CONFIRMATION) }
        }.isInstanceOf(PrivacyPostCommitException::class.java)
            .hasRootCauseMessage("programming defect")
    }

    private fun prepare(userId: UUID) {
        coEvery { reauthentication.requirePassword(userId, "password") } returns User(
            id = userId,
            email = "person@example.test",
            passwordHash = "encoded",
            fullName = "Person"
        )
        every { identityHasher.redisIdentity(any(), any()) } returns "lease-key"
        every { rateLimitStore.acquireLease("lease-key", 1, Duration.ofMinutes(10), any()) } returns
            Mono.just(ConcurrencyDecision(true, 1, Duration.ZERO))
        every { markerStore.create(userId, any()) } returns Mono.just(true)
        every { repository.references(userId) } returns Mono.just(AccountDeletionReferences("encrypted"))
        every { rateLimitStore.releaseLease("lease-key", any()) } returns Mono.just(true)
    }

    companion object {
        private val COUNTS = AccountDeletionCounts(1, 2, 3, 4, 1)
    }
}
