package com.duit.gmail

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.test.StepVerifier
import java.time.Instant
import java.util.UUID

class MockGmailProviderTest {
    @Test
    fun `returns realistic SEA eReceipt messages`() {
        StepVerifier.create(MockGmailMessageProvider().messages(connection()))
            .recordWith { mutableListOf() }
            .thenConsumeWhile { true }
            .consumeRecordedWith { messages ->
                assertEquals(4, messages.size)
                assertTrue(messages.any { it.subject.contains("GrabFood") })
                assertTrue(messages.any { it.sender.contains("tngdigital") })
                assertTrue(messages.any { it.subject.contains("Shopee", ignoreCase = true) })
                assertTrue(messages.any { it.sender.contains("zuscoffee") })
            }
            .verifyComplete()
    }

    private fun connection() = GmailConnection(
        id = UUID.randomUUID(),
        userId = UUID.randomUUID(),
        providerEmail = "mock@gmail.com",
        encryptedRefreshToken = null,
        scopes = GMAIL_READONLY_SCOPE,
        status = GmailConnectionStatus.connected,
        connectedAt = Instant.now(),
        disconnectedAt = null
    )
}
