package com.duit.ratelimit

import org.springframework.stereotype.Component
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Component
class RateLimitIdentityHasher(
    properties: RateLimitProperties
) {
    private val secret = properties.keySecret.toByteArray(Charsets.UTF_8)

    fun redisIdentity(policyName: String, subject: RateLimitSubject): String {
        require(policyName.isNotBlank()) { "Policy name must not be blank" }
        require(subject.type.isNotBlank()) { "Identity type must not be blank" }
        require(subject.canonicalValue.isNotBlank()) { "Canonical identity must not be blank" }

        val input = "$policyName:${subject.type}:${subject.canonicalValue}"
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(secret, HMAC_ALGORITHM))
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(input.toByteArray(Charsets.UTF_8)))
    }

    companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }
}
