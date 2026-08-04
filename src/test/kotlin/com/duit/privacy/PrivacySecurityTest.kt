package com.duit.privacy

import com.duit.user.User
import com.duit.user.UserRepository
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.password.PasswordEncoder
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class PrivacySecurityTest {
    @Test
    fun `password-bearing request DTOs redact their string form`() {
        assertThat(PrivacyExportRequest("secret-password").toString())
            .doesNotContain("secret-password")
            .contains("[REDACTED]")
        assertThat(DeleteAccountRequest("secret-password", ACCOUNT_DELETION_CONFIRMATION).toString())
            .doesNotContain("secret-password")
            .doesNotContain(ACCOUNT_DELETION_CONFIRMATION)
    }

    @Test
    fun `privacy reauthentication uses generic failure for wrong password and inactive account`() {
        val userId = UUID.randomUUID()
        val repository = mockk<UserRepository>()
        val encoder = mockk<PasswordEncoder>()
        val service = PrivacyReauthenticationService(repository, encoder)
        coEvery { repository.findById(userId) } returns user(userId)
        every { encoder.matches("wrong", "encoded") } returns false

        assertThatThrownBy { runBlocking { service.requirePassword(userId, "wrong") } }
            .isInstanceOf(PrivacyReauthenticationException::class.java)
            .hasMessage("Privacy reauthentication failed")

        coEvery { repository.findById(userId) } returns user(userId).copy(isActive = false)
        assertThatThrownBy { runBlocking { service.requirePassword(userId, "anything") } }
            .isInstanceOf(PrivacyReauthenticationException::class.java)
            .hasMessage("Privacy reauthentication failed")
    }

    @Test
    fun `CSV cells neutralise spreadsheet formulas and escape quotes`() {
        listOf("=SUM(A1:A2)", "+cmd", "-cmd", "@cmd", "\tcmd", "\rcmd").forEach { value ->
            assertThat(CsvSecurity.protect(value)).startsWith("'")
        }
        assertThat(CsvSecurity.row("normal", "a\"b"))
            .isEqualTo("\"normal\",\"a\"\"b\"\n")
    }

    @Test
    fun `ZIP entries and download filename cannot traverse paths`() {
        listOf("../secret.json", "/absolute.json", "folder/file.json", "token.exe").forEach { name ->
            assertThatThrownBy { ZipEntrySecurity.requireSafe(name) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        ZipEntrySecurity.requireSafe("manifest.json")
        assertThat(PrivacyExportService.DOWNLOAD_NAME).isEqualTo("duit-personal-data.zip")
    }

    @Test
    fun `allowlisted export DTOs serialize without authentication secrets or anomaly state`() {
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val now = Instant.parse("2026-08-02T00:00:00Z")
        val payload = mapper.writeValueAsString(
            listOf(
                ExportProfile(UUID.randomUUID(), "person@example.test", "Person", "MYR", true, now, now),
                ExportGmailConnection("provider@example.test", "gmail.readonly", "disconnected", now, now, now),
                ExportAnomaly("streaming-half-space-trees", 1, BigDecimal("0.5"), BigDecimal("0.9"), false, false, "Title", "Explanation", now, null)
            )
        )
        assertThat(payload).doesNotContain(
            "passwordHash",
            "password_hash",
            "encryptedRefreshToken",
            "refreshToken",
            "accessToken",
            "shareToken",
            "participantToken",
            "state"
        )
    }

    private fun user(id: UUID) = User(
        id = id,
        email = "person@example.test",
        passwordHash = "encoded",
        fullName = "Person"
    )
}
