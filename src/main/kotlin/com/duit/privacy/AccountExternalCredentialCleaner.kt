package com.duit.privacy

import reactor.core.publisher.Mono

interface AccountExternalCredentialCleaner {
    fun revokeGmailCredential(encryptedRefreshToken: String?): Mono<Void>
}
