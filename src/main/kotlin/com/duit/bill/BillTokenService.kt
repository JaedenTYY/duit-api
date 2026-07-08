package com.duit.bill

import org.springframework.stereotype.Service
import java.security.SecureRandom
import java.util.Base64

@Service
class BillTokenService {
    private val secureRandom = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun newShareToken(): String = newToken(32)
    fun newParticipantToken(): String = newToken(32)

    private fun newToken(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return encoder.encodeToString(bytes)
    }
}
