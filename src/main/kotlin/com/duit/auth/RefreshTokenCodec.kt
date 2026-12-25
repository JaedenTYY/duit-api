package com.duit.auth

import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Component
class RefreshTokenCodec(
    properties: RefreshSessionProperties
) {
    private val secureRandom = SecureRandom()
    private val hmacKey = SecretKeySpec(
        properties.keySecret.toByteArray(StandardCharsets.UTF_8),
        HMAC_ALGORITHM
    )

    fun generate(): RefreshTokenMaterial {
        val familySelector = randomUrlSafe(FAMILY_SELECTOR_BYTES)
        return materialFor(familySelector)
    }

    fun successor(current: RefreshTokenMaterial): RefreshTokenMaterial {
        val familySelector = current.rawToken.split('.')[1]
        val successor = materialFor(familySelector)
        require(successor.familyKey == current.familyKey)
        return successor
    }

    fun material(rawToken: String?): RefreshTokenMaterial? {
        if (rawToken.isNullOrBlank() || rawToken.length > MAX_TOKEN_LENGTH) return null
        val parts = rawToken.split('.')
        if (parts.size != 3 || parts[0] != TOKEN_VERSION) return null
        if (!isEncodedLength(parts[1], FAMILY_SELECTOR_BYTES) ||
            !isEncodedLength(parts[2], TOKEN_SECRET_BYTES)
        ) {
            return null
        }
        return try {
            val familyBytes = URL_DECODER.decode(parts[1])
            val secretBytes = URL_DECODER.decode(parts[2])
            if (familyBytes.size != FAMILY_SELECTOR_BYTES || secretBytes.size != TOKEN_SECRET_BYTES) {
                return null
            }
            RefreshTokenMaterial(
                rawToken = rawToken,
                familyKey = "duit:auth-session:family:${hmac("family\u0000${parts[1]}")}",
                tokenDigest = hmac("token\u0000$rawToken")
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun consumedKey(material: RefreshTokenMaterial): String =
        "${material.familyKey}:consumed"

    fun retryKey(material: RefreshTokenMaterial, requestId: UUID): String =
        "${material.familyKey}:retry:${hmac("retry\u0000${requestId.toString().lowercase()}")}"

    fun userFamilyIndexKey(userId: UUID): String =
        "duit:auth-session:user-families:${hmac("user-family-index\u0000${userId.toString().lowercase()}")}"

    fun deletedUserMarkerKey(userId: UUID): String =
        "duit:auth-session:deleted-user:${hmac("deleted-user-marker\u0000${userId.toString().lowercase()}")}"

    fun newResetToken(): String = randomUrlSafe(TOKEN_SECRET_BYTES)

    fun resetKey(token: String): String = "duit:password-reset:${hmac("password-reset\u0000$token")}"

    fun confirmKey(token: String): String = "duit:email-confirmation:${hmac("email-confirmation\u0000$token")}"

    fun passwordFingerprint(passwordHash: String): String = hmac("password-fingerprint\u0000$passwordHash")

    private fun randomUrlSafe(size: Int): String =
        ByteArray(size)
            .also(secureRandom::nextBytes)
            .let(URL_ENCODER::encodeToString)

    private fun materialFor(familySelector: String): RefreshTokenMaterial {
        val rawToken = "$TOKEN_VERSION.$familySelector.${randomUrlSafe(TOKEN_SECRET_BYTES)}"
        return material(rawToken)
            ?: error("Generated refresh token did not satisfy its own format")
    }

    private fun hmac(value: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(hmacKey)
        return URL_ENCODER.encodeToString(mac.doFinal(value.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun isEncodedLength(value: String, decodedBytes: Int): Boolean =
        value.length == ((decodedBytes * 8 + 5) / 6) && URL_SAFE.matches(value)

    companion object {
        const val TOKEN_SECRET_BYTES = 32
        private const val FAMILY_SELECTOR_BYTES = 16
        private const val TOKEN_VERSION = "v1"
        private const val MAX_TOKEN_LENGTH = 160
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private val URL_SAFE = Regex("^[A-Za-z0-9_-]+$")
        private val URL_ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val URL_DECODER = Base64.getUrlDecoder()
    }
}
