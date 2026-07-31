package com.duit.privacy

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Mono
import java.util.UUID

@Service
class PrivacyService(
    private val redisTemplate: org.springframework.data.redis.core.ReactiveStringRedisTemplate
) {
    @Transactional
    fun deleteAccount(userId: UUID): Mono<Void> {
        // Basic stub to pass compilation
        return Mono.empty()
    }
}
