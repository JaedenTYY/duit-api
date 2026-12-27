package com.duit.transaction

import com.duit.category.CategoryRepository
import com.duit.financial.FinancialValidationException
import com.duit.financial.ReportingPeriodPolicy
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.MerchantService
import com.duit.merchant.UserMerchantCategoryPreferenceService
import com.duit.privacy.DeletionGuard
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class TransactionFinancialCorrectnessTest {
    private val repository = mockk<TransactionRepository>()
    private val mutationRepository = mockk<TransactionMutationRepository>()
    private val service = TransactionService(
        transactionRepository = repository,
        transactionMutationRepository = mutationRepository,
        transactionProvenanceRepository = mockk(),
        transactionSummaryRepository = mockk(),
        merchantService = mockk<MerchantService>(),
        categoryResolutionService = mockk<MerchantCategoryResolutionService>(),
        preferenceService = mockk<UserMerchantCategoryPreferenceService>(),
        postWriteProcessors = listOf(mockk(relaxed = true)),
        deletionGuard = mockk<DeletionGuard>(relaxed = true),
        reportingPeriodPolicy = ReportingPeriodPolicy(),
        manualTransactionCommandPolicy = ManualTransactionCommandPolicy(
            com.duit.merchant.MerchantCanonicalizer()
        ),
        responseAssembler = TransactionResponseAssembler(
            com.duit.category.CategoryService(mockk<CategoryRepository>()),
            mockk<MerchantService>(),
            mockk { every { personalAmounts(any()) } returns Mono.just(emptyMap()) }
        )
    )

    @Test
    fun `update persists the same normalized operands used to derive amountMyr`() = runBlocking {
        val existing = transaction(currency = "SGD", amount = "10.0000", rate = "3.000000")
        every { mutationRepository.findForUpdate(existing.id!!, existing.userId) } returns reactor.core.publisher.Mono.just(existing)
        every { mutationRepository.update(existing, any(), existing.version) } answers {
            reactor.core.publisher.Mono.just(arg<Transaction>(1).copy(version = existing.version + 1))
        }

        val response = service.updateTransaction(
            existing.userId,
            existing.id!!,
            UpdateTransactionRequest(expectedVersion = existing.version, amount = "12.3400", fxRate = "3.456789")
        )

        assertEquals("12.3400", response.amount)
        assertEquals("3.456789", response.fxRate)
        assertEquals("42.6568", response.amountMyr)
        assertEquals(
            BigDecimal(response.amount).multiply(BigDecimal(response.fxRate)).setScale(4, java.math.RoundingMode.HALF_UP),
            BigDecimal(response.amountMyr)
        )
    }

    @Test
    fun `changing foreign currency requires a new rate`() = runBlocking {
        val existing = transaction(currency = "SGD", amount = "10.0000", rate = "3.000000")
        every { mutationRepository.findForUpdate(existing.id!!, existing.userId) } returns reactor.core.publisher.Mono.just(existing)

        assertThrows(FinancialValidationException::class.java) {
            runBlocking {
                service.updateTransaction(
                    existing.userId,
                    existing.id!!,
                    UpdateTransactionRequest(expectedVersion = existing.version, currency = "USD")
                )
            }
        }
    }

    @Test
    fun `moving a foreign expense to a different Malaysian date requires an explicit historical rate`() = runBlocking {
        val existing = transaction(currency = "SGD", amount = "10.0000", rate = "3.000000")
        every { mutationRepository.findForUpdate(existing.id!!, existing.userId) } returns reactor.core.publisher.Mono.just(existing)
        val moved = existing.occurredAt.plusSeconds(86_400)
        val request = UpdateTransactionRequest(expectedVersion = existing.version, occurredAt = moved)
        assertThrows(FinancialValidationException::class.java) {
            runBlocking { service.updateTransaction(existing.userId, existing.id!!, request) }
        }
        coEvery { mutationRepository.moveOccurredAt(existing, any(), existing.version) } answers {
            arg<Transaction>(1).copy(version = existing.version + 1)
        }
        val revised = service.updateTransaction(existing.userId, existing.id!!, request.copy(fxRate = "3.25"))
        assertEquals("32.5000", revised.amountMyr)
        assertEquals(moved, revised.occurredAt)
    }

    @Test
    fun `changing foreign currency to MYR uses canonical one`() = runBlocking {
        val existing = transaction(currency = "SGD", amount = "10.0000", rate = "3.000000")
        every { mutationRepository.findForUpdate(existing.id!!, existing.userId) } returns reactor.core.publisher.Mono.just(existing)
        every { mutationRepository.update(existing, any(), existing.version) } answers {
            reactor.core.publisher.Mono.just(arg<Transaction>(1).copy(version = existing.version + 1))
        }

        val response = service.updateTransaction(
            existing.userId,
            existing.id!!,
            UpdateTransactionRequest(expectedVersion = existing.version, currency = "MYR")
        )

        assertEquals("1.000000", response.fxRate)
        assertEquals("10.0000", response.amountMyr)
    }

    @Test
    fun `create rejects derived MYR overflow before repository persistence`() {
        val error = assertThrows(FinancialValidationException::class.java) {
            runBlocking {
                service.createTransaction(
                    UUID.randomUUID(),
                    CreateTransactionRequest(
                        amount = "50000000.0000",
                        currency = "SGD",
                        categoryId = null,
                        description = null,
                        occurredAt = Instant.parse("2026-07-01T00:00:00Z"),
                        fxRate = "2.000000",
                        merchantName = null
                    )
                )
            }
        }

        assertEquals("amountMyr", error.field)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `update rejects derived MYR overflow before repository persistence`() {
        val existing = transaction(currency = "SGD", amount = "10.0000", rate = "3.000000")
        every { mutationRepository.findForUpdate(existing.id!!, existing.userId) } returns reactor.core.publisher.Mono.just(existing)

        val error = assertThrows(FinancialValidationException::class.java) {
            runBlocking {
                service.updateTransaction(
                    existing.userId,
                    existing.id!!,
                    UpdateTransactionRequest(
                        expectedVersion = existing.version,
                        amount = "50000000.0000",
                        fxRate = "2.000000"
                    )
                )
            }
        }

        assertEquals("amountMyr", error.field)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    private fun transaction(currency: String, amount: String, rate: String) = Transaction(
        id = UUID.randomUUID(),
        userId = UUID.randomUUID(),
        amount = BigDecimal(amount),
        currency = currency,
        amountMyr = BigDecimal(amount).multiply(BigDecimal(rate)).setScale(4, java.math.RoundingMode.HALF_UP),
        fxRate = BigDecimal(rate),
        merchantId = null,
        categoryId = null,
        description = null,
        occurredAt = Instant.parse("2026-07-01T00:00:00Z")
    )
}
