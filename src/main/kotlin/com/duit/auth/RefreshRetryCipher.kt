package com.duit.auth

import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Component
class RefreshRetryCipher(
    properties: RefreshSessionProperties
) {
    private val key = SecretKeySpec(properties.encryptionKeyBytes(), "AES")
    private val secureRandom = SecureRandom()

    fun encrypt(successorToken: String): String {
        val nonce = ByteArray(NONCE_BYTES).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(AAD)
        val ciphertext = cipher.doFinal(successorToken.toByteArray(StandardCharsets.UTF_8))
        return ENCODER.encodeToString(nonce + ciphertext)
    }

    fun decrypt(encrypted: String): String {
        try {
            val bytes = DECODER.decode(encrypted)
            require(bytes.size > NONCE_BYTES + TAG_BYTES)
            val nonce = bytes.copyOfRange(0, NONCE_BYTES)
            val ciphertext = bytes.copyOfRange(NONCE_BYTES, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(AAD)
            return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (error: GeneralSecurityException) {
            throw InvalidRefreshSessionException(RefreshFailureReason.INVALID)
        } catch (error: IllegalArgumentException) {
            throw InvalidRefreshSessionException(RefreshFailureReason.INVALID)
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
        private val AAD = "duit-refresh-retry-v1".toByteArray(StandardCharsets.UTF_8)
        private val ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val DECODER = Base64.getUrlDecoder()
    }
}
