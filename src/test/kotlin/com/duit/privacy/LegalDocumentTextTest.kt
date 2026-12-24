package com.duit.privacy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource

class LegalDocumentTextTest {
    private fun bytes(type: LegalDocumentType, language: LegalLanguage) =
        ClassPathResource(LegalDocumentService.resourceName(type, "1.0", language)).contentAsByteArray

    @Test
    fun `published wording matches the hash recorded by its migration`() {
        val migration = ClassPathResource("db/migration/V23__legal_documents_and_consent.sql").contentAsByteArray.toString(Charsets.UTF_8)
        for (type in LegalDocumentType.entries) for (language in LegalLanguage.entries) {
            assertThat(migration).contains("('$type', '1.0', '$language', '${DriveReceiptService.sha256(bytes(type, language))}'")
        }
    }

    @Test
    fun `English and Bahasa Malaysia have the same numbered sections`() {
        for ((type, sections) in mapOf(LegalDocumentType.terms to 24, LegalDocumentType.privacy to 21)) {
            for (language in LegalLanguage.entries) {
                val numbers = bytes(type, language).toString(Charsets.UTF_8).lines()
                    .filter { it.startsWith("## ") }.map { it.removePrefix("## ").substringBefore('.').toInt() }
                assertThat(numbers).describedAs("$type $language").isEqualTo((1..sections).toList())
            }
        }
    }
}
