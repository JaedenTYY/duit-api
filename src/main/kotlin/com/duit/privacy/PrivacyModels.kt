package com.duit.privacy

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class PrivacyExportRequest(
    @field:NotBlank
    @field:Size(max = 128)
    @field:Schema(format = "password", accessMode = Schema.AccessMode.WRITE_ONLY)
    val currentPassword: String
) {
    override fun toString(): String = "PrivacyExportRequest(currentPassword=[REDACTED])"
}

data class DeleteAccountRequest(
    @field:NotBlank
    @field:Size(max = 128)
    @field:Schema(format = "password", accessMode = Schema.AccessMode.WRITE_ONLY)
    val currentPassword: String,
    @field:NotBlank
    @field:Size(max = 64)
    val confirmationPhrase: String
) {
    override fun toString(): String =
        "DeleteAccountRequest(currentPassword=[REDACTED], confirmationPhrase=[REDACTED])"
}

data class DeleteAccountResponse(
    val deleted: Boolean
)

data class AccountDeletionCounts(
    val receiptExtractions: Long,
    val insights: Long,
    val anomalyAlerts: Long,
    val transactions: Long,
    val users: Long
)

class PrivacyReauthenticationException : RuntimeException("Privacy reauthentication failed")
class PrivacyConfirmationException : RuntimeException("Account deletion confirmation is invalid")
class PrivacyConflictException : RuntimeException("A privacy operation is already in progress")
class AccountDeletionInProgressException : RuntimeException("Account deletion is in progress")
class PrivacyInfrastructureUnavailableException(cause: Throwable) :
    RuntimeException("Privacy safety infrastructure is unavailable", cause)
class PrivacyExportException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
class PrivacyExportTooLargeException : RuntimeException("Privacy export exceeded its configured size limit")
class PrivacyPostCommitException(cause: Throwable) :
    RuntimeException("Account data was deleted but session cleanup did not complete", cause)

const val ACCOUNT_DELETION_CONFIRMATION = "DELETE MY ACCOUNT"
