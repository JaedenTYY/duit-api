package com.duit.user

import com.duit.financial.FinancialValidationException
import com.duit.privacy.DeletionGuard
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class UserPreferencesServiceTest {
    private val users = mockk<UserRepository>()
    private val guard = mockk<DeletionGuard>(relaxed = true)
    private val service = UserPreferencesService(users, guard)
    private val userId = UUID.randomUUID()

    @Test
    fun `stores a supported currency in canonical form`() = runBlocking {
        coEvery { users.updatePreferredCurrency(userId, "SGD") } returns 1

        assertThat(service.update(userId, UpdatePreferencesRequest(" sgd ")).preferredCurrency).isEqualTo("SGD")
        coVerify { users.updatePreferredCurrency(userId, "SGD") }
    }

    @Test
    fun `rejects an unsupported currency without writing`() {
        assertThrows(FinancialValidationException::class.java) {
            runBlocking { service.update(userId, UpdatePreferencesRequest("XAU")) }
        }
        coVerify(exactly = 0) { users.updatePreferredCurrency(any(), any()) }
    }
}
