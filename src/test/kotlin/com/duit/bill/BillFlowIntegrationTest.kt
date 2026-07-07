package com.duit.bill

import com.duit.receipt.LineItem
import com.duit.receipt.ParsedReceipt
import com.duit.receipt.ocr.ExpenseOcrService
import com.duit.support.PostgresIntegrationTest
import com.duit.user.User
import com.duit.user.UserRepository
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ByteArrayResource
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.BodyInserters
import java.math.BigDecimal
import java.util.Base64
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
class BillFlowIntegrationTest : PostgresIntegrationTest() {
    @Autowired
    private lateinit var billService: BillService

    @Autowired
    private lateinit var billRepository: BillRepository

    @Autowired
    private lateinit var billItemRepository: BillItemRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @MockkBean
    private lateinit var expenseOcrService: ExpenseOcrService

    @Test
    fun `creates and retrieves a bill with all items`() = runBlocking {
        val user = createUser()
        coEvery { expenseOcrService.parse(any()) } returns
            Pair(receipt(), "merchant raw OCR")

        val response = billService.createFromReceipt(requireNotNull(user.id), byteArrayOf(1, 2, 3))
        val persistedBill = billRepository.findById(response.id)
        val persistedItems = billItemRepository.findByBillIdOrderByCreatedAtAsc(response.id).toList()

        assertEquals("Kedai Makan", persistedBill?.merchantName)
        assertEquals(BigDecimal("25.5000"), persistedBill?.totalAmount)
        assertEquals("MYR", persistedBill?.currency)
        assertEquals(2, persistedItems.size)
        assertEquals(response.items.map { it.id }.toSet(), persistedItems.mapNotNull { it.id }.toSet())
    }

    @Test
    fun `rolls back the bill and earlier items when a later item insert fails`() {
        val user = runBlocking { createUser() }
        val ownerUserId = requireNotNull(user.id)
        val billCountBefore = runBlocking { billRepository.count() }
        val itemCountBefore = runBlocking { billItemRepository.count() }
        coEvery { expenseOcrService.parse(any()) } returns Pair(
            receipt(
                total = "3.00",
                lineItems = listOf(
                    item(description = "Valid item", unitPrice = "3.00", lineTotal = "3.00"),
                    item(
                        description = "Overflows NUMERIC(12,4)",
                        unitPrice = "100000000.00",
                        lineTotal = "100000000.00"
                    )
                )
            ),
            "merchant raw OCR"
        )

        assertThrows(DataAccessException::class.java) {
            runBlocking {
                billService.createFromReceipt(ownerUserId, byteArrayOf(1, 2, 3))
            }
        }

        runBlocking {
            assertEquals(billCountBefore, billRepository.count())
            assertEquals(itemCountBefore, billItemRepository.count())
            assertEquals(emptyList<Bill>(), billRepository.findByOwnerUserId(ownerUserId).toList())
        }
    }

    @Test
    fun `accepts an authenticated multipart image and returns the persisted bill`() = runBlocking {
        val user = createUser()
        val userId = requireNotNull(user.id)
        coEvery { expenseOcrService.parse(any()) } returns
            Pair(receipt(currency = "SGD"), "merchant raw OCR")

        val image = object : ByteArrayResource(Base64.getDecoder().decode(TEST_PNG)) {
            override fun getFilename(): String = "receipt.png"
        }
        val multipart = MultipartBodyBuilder().apply {
            part("file", image).contentType(MediaType.IMAGE_PNG)
        }.build()
        val authentication = UsernamePasswordAuthenticationToken(
            userId,
            null,
            listOf(SimpleGrantedAuthority("ROLE_USER"))
        )

        webTestClient
            .mutateWith(mockAuthentication(authentication))
            .post()
            .uri("/bills/from-receipt")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(BodyInserters.fromMultipartData(multipart))
            .exchange()
            .expectStatus().isCreated
            .expectBody()
            .jsonPath("$.data.ownerUserId").isEqualTo(userId.toString())
            .jsonPath("$.data.merchantName").isEqualTo("Kedai Makan")
            .jsonPath("$.data.totalAmount").isEqualTo("25.5000")
            .jsonPath("$.data.currency").isEqualTo("SGD")
            .jsonPath("$.data.status").isEqualTo("draft")
            .jsonPath("$.data.items.length()").isEqualTo(2)
            .jsonPath("$.data.items[0].name").isEqualTo("Nasi Lemak")
            .jsonPath("$.data.items[0].lineTotal").isEqualTo("16.0000")
    }

    @Test
    fun `surfaces OCR failures as a typed bill error`() {
        coEvery { expenseOcrService.parse(any()) } throws IllegalStateException("provider unavailable")

        val error = assertThrows(BillOcrException::class.java) {
            runBlocking {
                billService.createFromReceipt(UUID.randomUUID(), byteArrayOf(1, 2, 3))
            }
        }

        assertEquals("The receipt image could not be read. Try a clearer image.", error.message)
    }

    @Test
    fun `surfaces invalid mapped receipt data as a typed bill error`() {
        coEvery { expenseOcrService.parse(any()) } returns Pair(
            receipt(
                total = "8.00",
                lineItems = listOf(
                    item(qty = 2, description = "Inconsistent item", unitPrice = "5.00", lineTotal = "8.00")
                )
            ),
            "merchant raw OCR"
        )

        val error = assertThrows(InvalidBillReceiptException::class.java) {
            runBlocking {
                billService.createFromReceipt(UUID.randomUUID(), byteArrayOf(1, 2, 3))
            }
        }

        assertEquals(
            "Receipt line item 1 total is inconsistent with quantity and unit price",
            error.message
        )
    }

    private suspend fun createUser(): User = userRepository.save(
        User(
            email = "bill-${UUID.randomUUID()}@example.com",
            passwordHash = "test-password-hash",
            fullName = "Bill Test User"
        )
    )

    private fun receipt(
        total: String = "25.50",
        currency: String = "MYR",
        lineItems: List<LineItem> = listOf(
            item(qty = 2, description = "Nasi Lemak", unitPrice = "8.00", lineTotal = "16.00"),
            item(description = "Teh Tarik", unitPrice = "9.50", lineTotal = "9.50")
        )
    ) = ParsedReceipt(
        merchant = "Kedai Makan",
        branch = null,
        brn = null,
        sstNo = null,
        date = null,
        receiptRef = null,
        lineItems = lineItems,
        discount = null,
        subtotal = null,
        serviceCharge = null,
        sst = null,
        rounding = null,
        total = BigDecimal(total),
        paymentMethod = null,
        currency = currency
    )

    private fun item(
        qty: Int = 1,
        description: String,
        unitPrice: String,
        lineTotal: String
    ) = LineItem(
        qty = qty,
        code = null,
        description = description,
        unitPrice = BigDecimal(unitPrice),
        lineTotal = BigDecimal(lineTotal)
    )

    private companion object {
        const val TEST_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII="
    }
}
