package com.duit.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Locale

class EmailAddressTest {

    @Test
    fun `normalization trims and uses locale-independent lowercase`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(
                "i.person@example.test",
                EmailAddress.normalize("  I.Person@EXAMPLE.TEST  ")
            )
        } finally {
            Locale.setDefault(previous)
        }
    }
}
