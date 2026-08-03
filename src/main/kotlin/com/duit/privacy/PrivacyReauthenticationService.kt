package com.duit.privacy

import com.duit.user.User
import com.duit.user.UserRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.mono
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.UUID

@Service
class PrivacyReauthenticationService(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder
) {
    fun requirePasswordReactive(userId: UUID, currentPassword: String): Mono<User> =
        mono { requirePassword(userId, currentPassword) }

    suspend fun requirePassword(userId: UUID, currentPassword: String): User {
        val user = userRepository.findById(userId)
            ?.takeIf { it.isActive }
            ?: throw PrivacyReauthenticationException()
        val matches = Mono.fromCallable {
            passwordEncoder.matches(currentPassword, user.passwordHash)
        }
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()
        if (!matches) throw PrivacyReauthenticationException()
        return user
    }
}
