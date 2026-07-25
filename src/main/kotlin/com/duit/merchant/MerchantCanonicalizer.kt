package com.duit.merchant

import org.springframework.stereotype.Component
import java.util.Locale

@Component
class MerchantCanonicalizer {
    fun canonicalise(name: String): String = name.lowercase(Locale.ROOT)
        .trim()
        .replace(Regex("[^a-z0-9]"), "")
}
