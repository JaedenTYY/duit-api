package com.duit.auth

import com.duit.email.AzureEmailClient
import com.duit.email.duitEmail
import com.duit.email.inBackground
import com.duit.user.User
import com.duit.user.UserRepository
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class AccessRequestResponse(
    val id: UUID,
    val fullName: String,
    val email: String,
    val emailConfirmed: Boolean,
    val requestedAt: Instant
)

/** Who may sign up. Invite-only unless switched off, so a missing setting never opens Duit to everyone. */
@Component
class BetaAccess(
    @Value("\${app.beta.invite-only:true}") val inviteOnly: Boolean,
    @Value("\${app.beta.approver-emails:}") approverEmails: String
) {
    val approvers: Set<String> = approverEmails.split(',').filter(String::isNotBlank).map(EmailAddress::normalize).toSet()

    /** An approver must be let in like anyone else, so signing up with an approver's address gives nothing. */
    fun isApprover(user: User): Boolean = user.approvedAt != null && user.isActive && user.email in approvers
}

/**
 * Everything between signing up and the first sign-in: confirming the email address, then waiting to be approved.
 * An account with no approval has no session, so nothing else in the API has to know about it.
 */
@Service
class AccountAccessService(
    private val users: UserRepository,
    private val redis: ReactiveStringRedisTemplate,
    private val tokenCodec: RefreshTokenCodec,
    private val properties: RefreshSessionProperties,
    private val email: AzureEmailClient,
    private val beta: BetaAccess,
    @Value("\${email.password-reset-url:}") private val resetUrl: String
) {
    /** Returns at once for every address, so neither the answer nor its timing says whether an account exists. */
    fun requestLink(address: String) {
        if (email.enabled) inBackground("email confirmation link") { sendLink(address) }
    }

    internal suspend fun sendLink(address: String) {
        val user = users.findByEmail(EmailAddress.normalize(address))
            ?.takeIf { it.isActive && it.emailConfirmedAt == null } ?: return
        val token = tokenCodec.newResetToken()
        redis.opsForValue().set(tokenCodec.confirmKey(token), user.id.toString(), LINK_TTL)
            .timeout(properties.redisTimeout)
            .awaitSingle()
        email.send(
            duitEmail(
                to = user.email,
                title = "Confirm your email",
                intro = "Someone asked to join Duit with this address. If it was you, confirm it here.",
                // After '#', so the code never reaches a server log or a Referer header.
                button = "Confirm my email" to "${page("/confirm-email")}#token=$token",
                note = "The link works for 24 hours. If this wasn't you, ignore this email."
            )
        ).awaitSingleOrNull()
    }

    /** Opening the link twice is fine. Returns whether the person still has to wait for an approval. */
    suspend fun confirm(token: String): Boolean {
        val userId = redis.opsForValue().get(tokenCodec.confirmKey(token))
            .timeout(properties.redisTimeout)
            .onErrorMap { RefreshSessionUnavailableException(it) }
            .awaitSingleOrNull()?.let(UUID::fromString) ?: throw InvalidConfirmationLinkException()
        val first = users.confirmEmail(userId, approve = !beta.inviteOnly) == 1L
        val user = users.findById(userId)?.takeIf { it.isActive } ?: throw InvalidConfirmationLinkException()
        if (first && user.approvedAt == null) inBackground("join request notice") { notifyApprovers(user) }
        return user.approvedAt == null
    }

    internal suspend fun notifyApprovers(user: User) = beta.approvers.forEach { approver ->
        email.send(
            duitEmail(
                to = approver,
                title = "Someone wants to join Duit",
                intro = "${user.fullName} (${user.email}) confirmed their email and is waiting for you.",
                button = "Review requests" to page("/admin"),
                note = "They can't sign in until you approve them."
            )
        ).awaitSingleOrNull()
    }

    suspend fun waiting(approverId: UUID): List<AccessRequestResponse> {
        requireApprover(approverId)
        return users.findWaiting().map {
            AccessRequestResponse(requireNotNull(it.id), it.fullName, it.email, it.emailConfirmedAt != null, it.createdAt)
        }.toList()
    }

    suspend fun approve(approverId: UUID, userId: UUID) {
        requireApprover(approverId)
        if (users.approve(userId) != 1L) throw AccessRequestNotFoundException()
        val user = users.findById(userId) ?: return
        if (email.enabled) inBackground("approval notice") { email.send(approvedEmail(user)).awaitSingleOrNull() }
    }

    /** Deletes the request and everything typed in it. An account that was let in is never touched. */
    suspend fun decline(approverId: UUID, userId: UUID) {
        requireApprover(approverId)
        if (users.deleteWaiting(userId) != 1L) throw AccessRequestNotFoundException()
    }

    private fun approvedEmail(user: User) = duitEmail(
        to = user.email,
        title = "You're in",
        intro = "Your Duit account is ready.",
        button = "Sign in" to page("/login"),
        note = "Use the email and password you signed up with."
    )

    /** 404, so nobody else can tell that these pages exist. Checked again on every request. */
    suspend fun requireApprover(userId: UUID) {
        if (users.findById(userId)?.let(beta::isApprover) != true) throw AccessRequestNotFoundException()
    }

    // Same site as the reset page, so one address is configured, never two that can disagree.
    private fun page(path: String) = URI.create(resetUrl).resolve(path).toString()

    companion object {
        val LINK_TTL: Duration = Duration.ofHours(24)
    }
}

class InvalidConfirmationLinkException : RuntimeException("Confirmation link is invalid or expired")
class EmailNotConfirmedException : RuntimeException("The email address has not been confirmed")
class WaitingForApprovalException : RuntimeException("The account has not been approved")
class AccessRequestNotFoundException : RuntimeException("Access request not found")
