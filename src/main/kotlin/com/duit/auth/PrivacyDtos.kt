package com.duit.auth

import jakarta.validation.constraints.NotBlank

data class ExportRequest(
    @field:NotBlank
    val currentPassword: String
)

data class DeleteAccountRequest(
    @field:NotBlank
    val currentPassword: String,
    @field:NotBlank
    val confirmationPhrase: String
)

data class GmailDisconnectRequest(
    val deleteExtractions: Boolean = false
)
