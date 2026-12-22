package com.duit.auth

import com.duit.email.AzureEmailClient
import com.duit.email.EmailMessage
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.user.UserRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.UUID

/**
 * Emails a one-time link and sets the new password. Redis holds only a keyed hash of the link's code, next to a
 * fingerprint of the current password, so changing the password ends every link already sent.
 */
@Service
class PasswordResetService(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val redis: ReactiveStringRedisTemplate,
    private val tokenCodec: RefreshTokenCodec,
    private val sessionStore: RefreshSessionStore,
    private val jwtService: JwtService,
    private val properties: RefreshSessionProperties,
    private val email: AzureEmailClient,
    @Value("\${email.password-reset-url:}") private val resetUrl: String
) {
    /** Returns at once for every address, so neither the answer nor its timing says whether an account exists. */
    fun requestLink(address: String) {
        if (!email.enabled) throw ProviderFailure(ProviderFailureReason.CONFIGURATION)
        inBackground("password reset link") { sendLink(address) }
    }

    fun notifyChanged(address: String) = inBackground("password changed notice") {
        email.send(changedEmail(address)).awaitSingleOrNull()
    }

    internal suspend fun sendLink(address: String) {
        val user = userRepository.findByEmail(EmailAddress.normalize(address))?.takeIf { it.isActive } ?: return
        val token = tokenCodec.newResetToken()
        redis.opsForValue()
            .set(tokenCodec.resetKey(token), "${user.id}:${tokenCodec.passwordFingerprint(user.passwordHash)}", LINK_TTL)
            .timeout(properties.redisTimeout)
            .awaitSingle()
        // After '#', so the code never reaches a server log or a Referer header.
        email.send(linkEmail(user.email, "$resetUrl#token=$token")).awaitSingleOrNull()
    }

    /**
     * Returns the account's email. The sign-outs run before the commit: if they fail, the old password and the
     * link both still work and the user can try again.
     */
    @Transactional
    suspend fun reset(token: String, newPassword: String): String {
        val (userId, fingerprint) = redis.opsForValue().get(tokenCodec.resetKey(token))
            .timeout(properties.redisTimeout)
            .onErrorMap { RefreshSessionUnavailableException(it) }
            .awaitSingleOrNull()?.split(':') ?: throw InvalidResetLinkException()
        val user = userRepository.findById(UUID.fromString(userId))
            ?.takeIf { it.isActive && tokenCodec.passwordFingerprint(it.passwordHash) == fingerprint }
            ?: throw InvalidResetLinkException()
        val encoded = Mono.fromCallable { requireNotNull(passwordEncoder.encode(newPassword)) }
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()
        val id = requireNotNull(user.id)
        // Two uses at once: the second waits for the first, then no longer matches the old password.
        if (userRepository.replacePassword(id, user.passwordHash, encoded) != 1L) throw InvalidResetLinkException()
        sessionStore.revokeSessions(id).awaitSingle()
        jwtService.blockTokensIssuedUntilNow(id)
        return user.email
    }

    private fun inBackground(what: String, work: suspend () -> Unit) {
        // shortcut: a restart in these few seconds loses the email; use an outbox table if that ever matters.
        mono { work() }.subscribe({}, { log.warn("Could not send {}: {}", what, it.javaClass.simpleName) })
    }

    private fun linkEmail(to: String, link: String) = EmailMessage(
        to = to,
        subject = "Reset your Duit password",
        plainText = "Someone asked to reset the password for your Duit account.\n\n" +
            "Choose a new password: $link\n\nThe link works once and expires in 30 minutes. " +
            "If this wasn't you, ignore this email and your password stays the same.",
        html = "<p>Someone asked to reset the password for your Duit account.</p>" +
            "<p><a href=\"$link\">Choose a new password</a></p><p>The link works once and expires in 30 minutes. " +
            "If this wasn't you, ignore this email and your password stays the same.</p>"
    )

    private fun changedEmail(to: String): EmailMessage {
        val text = "Your Duit password was changed, and Duit signed you out on every device. " +
            "If this wasn't you, use \"Forgot password?\" on the sign-in page to choose a new one now."
        return EmailMessage(to, "Your Duit password was changed", text, "<p>$text</p>")
    }

    companion object {
        val LINK_TTL: Duration = Duration.ofMinutes(30)
        private val log = LoggerFactory.getLogger(PasswordResetService::class.java)
    }
}

class InvalidResetLinkException : RuntimeException("Password reset link is invalid or expired")
