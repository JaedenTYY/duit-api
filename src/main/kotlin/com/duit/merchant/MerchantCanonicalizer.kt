package com.duit.merchant

import org.springframework.stereotype.Component
import java.util.Locale

@Component
class MerchantCanonicalizer {
    fun canonicalise(name: String): String = name.lowercase(Locale.ROOT)
        .trim()
        .replace(Regex("[^a-z0-9]"), "")

    fun validate(name: String): ValidatedMerchantName {
        val displayName = name.trim()
        if (displayName.isEmpty() || displayName.length > MAX_MERCHANT_NAME_LENGTH) {
            throw InvalidMerchantNameException()
        }

        val canonical = canonicalise(displayName)
        if (canonical.isEmpty()) {
            throw InvalidMerchantNameException()
        }

        return ValidatedMerchantName(displayName, canonical)
    }

    companion object {
        const val MAX_MERCHANT_NAME_LENGTH = 255
    }
}

data class ValidatedMerchantName(
    val displayName: String,
    val canonical: String
)
