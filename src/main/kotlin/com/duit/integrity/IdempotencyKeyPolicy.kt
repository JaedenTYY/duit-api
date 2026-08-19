package com.duit.integrity

import org.springframework.stereotype.Component
import java.security.MessageDigest

@Component
class IdempotencyKeyPolicy {
    fun keyHash(rawKey: String): String {
        if (!KEY_PATTERN.matches(rawKey)) throw InvalidIdempotencyKeyException()
        return sha256(rawKey)
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        private val KEY_PATTERN = Regex("^[A-Za-z0-9._:-]{1,128}$")
    }
}

class InvalidIdempotencyKeyException : RuntimeException("Invalid idempotency key")
class IdempotencyConflictException : RuntimeException("Idempotency key was used for a different request")
class IdempotencyInProgressException : RuntimeException("Idempotent operation is still in progress")
