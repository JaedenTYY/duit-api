package com.duit.auth

import com.fasterxml.jackson.databind.util.StdConverter
import java.util.Locale

object EmailAddress {
    fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT)
}

class EmailNormalizationConverter : StdConverter<String, String>() {
    override fun convert(value: String): String = EmailAddress.normalize(value)
}
