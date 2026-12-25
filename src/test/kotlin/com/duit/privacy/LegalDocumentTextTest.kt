package com.duit.privacy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource

class LegalDocumentTextTest {
    private fun bytes(type: LegalDocumentType, version: String, language: LegalLanguage) =
        ClassPathResource(LegalDocumentService.resourceName(type, version, language)).contentAsByteArray

    @Test
    fun `published wording matches the hash recorded by its migration`() {
        for ((type, version, script) in PUBLISHED) for (language in LegalLanguage.entries) {
            assertThat(ClassPathResource("db/migration/$script").contentAsByteArray.toString(Charsets.UTF_8))
                .contains("('$type', '$version', '$language', '${DriveReceiptService.sha256(bytes(type, version, language))}'")
        }
    }

    @Test
    fun `English and Bahasa Malaysia have the same numbered sections`() {
        for ((type, version) in PUBLISHED) for (language in LegalLanguage.entries) {
            val numbers = bytes(type, version, language).toString(Charsets.UTF_8).lines()
                .filter { it.startsWith("## ") }.map { it.removePrefix("## ").substringBefore('.').toInt() }
            val sections = if (type == LegalDocumentType.terms) 24 else 21
            assertThat(numbers).describedAs("$type $version $language").isEqualTo((1..sections).toList())
        }
    }

    private companion object {
        /** Every version ever published stays, because people's confirmations point at it. */
        val PUBLISHED = listOf(
            Triple(LegalDocumentType.terms, "1.0", "V23__legal_documents_and_consent.sql"),
            Triple(LegalDocumentType.privacy, "1.0", "V23__legal_documents_and_consent.sql"),
            Triple(LegalDocumentType.privacy, "1.1", "V25__privacy_notice_1_1.sql"),
            Triple(LegalDocumentType.privacy, "1.2", "V26__one_split_payer_qr.sql"),
            Triple(LegalDocumentType.privacy, "1.3", "V28__invite_only_sign_up.sql")
        )
    }
}
