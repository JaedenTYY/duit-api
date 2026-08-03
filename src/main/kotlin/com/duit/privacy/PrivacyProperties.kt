package com.duit.privacy

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

@Validated
@ConfigurationProperties(prefix = "app.privacy")
data class PrivacyProperties(
    val exportRoot: String = "/tmp/duit-privacy-exports",
    val exportPageSize: Int = 500,
    val exportBufferSize: Int = 64 * 1024,
    val maximumZipBytes: Long = 500L * 1024 * 1024,
    val staleExportAge: Duration = Duration.ofHours(24),
    val lifecycleCleanupInterval: Duration = Duration.ofHours(1),
    val deletionLeaseDuration: Duration = Duration.ofMinutes(10),
    val gmailRevocationTimeout: Duration = Duration.ofSeconds(5),
    val guestBillRetention: Duration = Duration.ofDays(30),
    val applicationVersion: String = "0.0.1-SNAPSHOT",
    val applicationCommit: String = "unknown"
) {
    init {
        require(exportRoot.isNotBlank()) { "app.privacy.export-root must not be blank" }
        require(exportPageSize in 1..5_000) {
            "app.privacy.export-page-size must be between 1 and 5000"
        }
        require(exportBufferSize in 4 * 1024..1024 * 1024) {
            "app.privacy.export-buffer-size must be between 4 KiB and 1 MiB"
        }
        require(maximumZipBytes in 1024L..2L * 1024 * 1024 * 1024) {
            "app.privacy.maximum-zip-bytes must be between 1 KiB and 2 GiB"
        }
        require(staleExportAge >= Duration.ofHours(1)) {
            "app.privacy.stale-export-age must be at least one hour"
        }
        require(lifecycleCleanupInterval in Duration.ofMinutes(1)..Duration.ofDays(1)) {
            "app.privacy.lifecycle-cleanup-interval must be between one minute and one day"
        }
        require(deletionLeaseDuration in Duration.ofMinutes(1)..Duration.ofMinutes(30)) {
            "app.privacy.deletion-lease-duration must be between one and thirty minutes"
        }
        require(gmailRevocationTimeout in Duration.ofSeconds(1)..Duration.ofSeconds(30)) {
            "app.privacy.gmail-revocation-timeout must be between one and thirty seconds"
        }
        require(!guestBillRetention.isNegative) {
            "app.privacy.guest-bill-retention must not be negative"
        }
    }
}

@Configuration
@EnableConfigurationProperties(PrivacyProperties::class)
class PrivacyConfiguration
