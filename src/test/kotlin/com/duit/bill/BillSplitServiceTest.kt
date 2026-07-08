package com.duit.bill

import com.duit.receipt.ExtractedReceiptData
import com.duit.receipt.LineItem
import com.duit.receipt.ReceiptExtractionResponse
import com.duit.receipt.ReceiptService
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePart
import reactor.core.publisher.Flux
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class BillSplitServiceTest {
    private val receiptService = mockk<ReceiptService>()
    private val billRepository = mockk<BillRepository>()
    private val billItemRepository = mockk<BillItemRepository>()
    private val participantRepository = mockk<BillParticipantRepository>()
    private val claimRepository = mockk<BillItemClaimRepository>()
    private val qrRepository = mockk<PaymentQrProfileRepository>()
    private val qrService = mockk<PaymentQrProfileService>()
    private val tokenService = mockk<BillTokenService>()
    private val service = BillSplitService(
        receiptService,
        billRepository,
        billItemRepository,
        participantRepository,
        claimRepository,
        qrRepository,
        qrService,
        tokenService,
        BillShareCalculator()
    )

    @Test
    fun `creates bill split from receipt`() = runBlocking {
        val ownerId = UUID.randomUUID()
        val billId = UUID.randomUUID()
        coEvery { receiptService.processReceipt(ownerId, any(), MediaType.IMAGE_JPEG_VALUE) } returns receiptResponse()
        coEvery { qrService.defaultOrSelectedProfile(ownerId, null) } returns null
        every { tokenService.newShareToken() } returns "share-token"
        coEvery { billRepository.save(any()) } answers {
            firstArg<Bill>().copy(id = billId)
        }
        every { billItemRepository.saveAll(any<Iterable<BillItem>>()) } answers {
            flowOf(
                *firstArg<Iterable<BillItem>>()
                    .map { it.copy(id = UUID.randomUUID()) }
                    .toList()
                    .toTypedArray()
            )
        }

        val response = service.createFromReceipt(ownerId, imagePart())

        assertEquals(billId, response.id)
        assertEquals("share-token", response.shareToken)
        assertEquals("Kedai Makan", response.merchantName)
        assertEquals("100.0000", response.subtotal)
        assertEquals("10.0000", response.taxAmount)
        assertEquals("110.0000", response.totalAmount)
        assertEquals(2, response.items.size)
    }

    @Test
    fun `guest can load bill by valid share token`() = runBlocking {
        val bill = bill()
        val billId = requireNotNull(bill.id)
        coEvery { billRepository.findByShareToken("valid") } returns bill
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf(item(billId))

        val response = service.getGuestBill("valid")

        assertEquals("Kedai Makan", response.merchantName)
        assertEquals("115.0000", response.totalAmount)
        assertEquals(1, response.items.size)
    }

    @Test
    fun `invalid share token returns safe error`() {
        coEvery { billRepository.findByShareToken("invalid") } returns null

        assertThrows(GuestBillNotFoundException::class.java) {
            runBlocking { service.getGuestBill("invalid") }
        }
    }

    @Test
    fun `expired share token returns safe error`() {
        coEvery { billRepository.findByShareToken("expired") } returns bill(
            expiresAt = Instant.now().minusSeconds(60)
        )

        assertThrows(BillExpiredException::class.java) {
            runBlocking { service.getGuestBill("expired") }
        }
    }

    @Test
    fun `guest can join with display name`() = runBlocking {
        val bill = bill()
        val billId = requireNotNull(bill.id)
        val participantId = UUID.randomUUID()
        coEvery { billRepository.findByShareToken("valid") } returns bill
        every { tokenService.newParticipantToken() } returns "participant-token"
        coEvery { participantRepository.save(any()) } answers {
            firstArg<BillParticipant>().copy(id = participantId)
        }
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf()
        every { claimRepository.findByParticipantId(participantId) } returns flowOf()

        val response = service.joinGuestBill("valid", JoinBillRequest(displayName = "Ali"))

        assertEquals("participant-token", response.participantToken)
        assertEquals("Ali", response.summary.displayName)
        assertEquals("0", response.summary.totalOwed)
    }

    @Test
    fun `guest can select items and tax service are allocated proportionally`() = runBlocking {
        val bill = bill()
        val billId = requireNotNull(bill.id)
        val participantId = UUID.randomUUID()
        val participant = participant(billId, participantId)
        val firstItem = item(billId, lineTotal = "60.00")
        val secondItem = item(billId, lineTotal = "40.00")
        var claims = emptyList<BillItemClaim>()
        var savedParticipant = participant

        coEvery { billRepository.findByShareToken("valid") } returns bill
        coEvery { participantRepository.findByParticipantToken("participant-token") } returns participant
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf(firstItem, secondItem)
        coJustRun { claimRepository.deleteByParticipantId(participantId) }
        every { claimRepository.saveAll(any<Iterable<BillItemClaim>>()) } answers {
            val incoming = firstArg<Iterable<BillItemClaim>>().toList()
            claims = incoming.map { claim ->
                claim.copy(id = claim.id ?: UUID.randomUUID())
            }
            flowOf(*claims.toTypedArray())
        }
        every { claimRepository.findByBillId(billId) } answers { flowOf(*claims.toTypedArray()) }
        every { participantRepository.findByBillIdOrderByJoinedAtAsc(billId) } returns flowOf(participant)
        coEvery { participantRepository.save(any()) } answers {
            savedParticipant = firstArg()
            savedParticipant
        }
        coEvery { participantRepository.findById(participantId) } answers { savedParticipant }
        every { claimRepository.findByParticipantId(participantId) } answers { flowOf(*claims.toTypedArray()) }

        val response = service.selectGuestItems(
            "valid",
            SelectBillItemsRequest(
                participantToken = "participant-token",
                itemIds = listOf(secondItem.id!!)
            )
        )

        assertEquals("40.00", response.subtotalShare)
        assertEquals("4.00", response.taxShare)
        assertEquals("2.00", response.serviceChargeShare)
        assertEquals("46.00", response.totalOwed)
        assertEquals(1, response.selectedItems.size)
    }

    @Test
    fun `owner can view participant selections and mark participant paid`() = runBlocking {
        val ownerId = UUID.randomUUID()
        val bill = bill(ownerUserId = ownerId)
        val billId = requireNotNull(bill.id)
        val participantId = UUID.randomUUID()
        val participant = participant(billId, participantId).copy(totalOwed = BigDecimal("46.00"))
        val selectedItem = item(billId, lineTotal = "40.00")
        val claim = BillItemClaim(
            id = UUID.randomUUID(),
            participantId = participantId,
            billItemId = selectedItem.id!!,
            allocatedAmount = BigDecimal("40.00")
        )

        coEvery { billRepository.findByIdAndOwnerUserId(billId, ownerId) } returns bill
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf(selectedItem)
        every { participantRepository.findByBillIdOrderByJoinedAtAsc(billId) } returns flowOf(participant)
        every { claimRepository.findByParticipantId(participantId) } returns flowOf(claim)
        coEvery { participantRepository.findByIdAndBillId(participantId, billId) } returns participant
        coEvery { participantRepository.save(any()) } answers { firstArg() }

        val participants = service.getParticipants(ownerId, billId)
        val paid = service.markPaid(ownerId, billId, MarkPaidRequest(participantId, true))

        assertEquals(1, participants.size)
        assertEquals("Nasi Lemak", participants.single().selectedItems.single().itemName)
        assertEquals(true, paid.isPaid)
    }

    private fun receiptResponse() = ReceiptExtractionResponse(
        extractionId = UUID.randomUUID(),
        extractedData = ExtractedReceiptData(
            merchantName = "Kedai Makan",
            merchantCategoryHint = "Food",
            date = "2026-07-08",
            currency = "MYR",
            lineItems = listOf(
                LineItem(name = "Nasi Lemak", qty = 1.0, unitPrice = 60.0),
                LineItem(name = "Teh Tarik", qty = 1.0, unitPrice = 40.0)
            ),
            subtotal = 100.0,
            tax = 10.0,
            total = 110.0,
            paymentMethod = "card",
            confidence = "high"
        ),
        rawOcrText = "receipt text",
        confidence = "high"
    )

    private fun bill(
        id: UUID = UUID.randomUUID(),
        ownerUserId: UUID = UUID.randomUUID(),
        expiresAt: Instant = Instant.now().plusSeconds(3600)
    ) = Bill(
        id = id,
        ownerUserId = ownerUserId,
        merchantName = "Kedai Makan",
        shareToken = "valid",
        currency = "MYR",
        subtotal = BigDecimal("100.0000"),
        taxAmount = BigDecimal("10.0000"),
        serviceCharge = BigDecimal("5.0000"),
        totalAmount = BigDecimal("115.0000"),
        expiresAt = expiresAt
    )

    private fun item(
        billId: UUID,
        id: UUID = UUID.randomUUID(),
        lineTotal: String = "40.00"
    ) = BillItem(
        id = id,
        billId = billId,
        name = "Nasi Lemak",
        quantity = BigDecimal.ONE,
        unitPrice = BigDecimal(lineTotal),
        lineTotal = BigDecimal(lineTotal)
    )

    private fun participant(billId: UUID, id: UUID) = BillParticipant(
        id = id,
        billId = billId,
        displayName = "Ali",
        participantToken = "participant-token"
    )

    private fun imagePart(): FilePart {
        val headers = HttpHeaders().apply { contentType = MediaType.IMAGE_JPEG }
        val buffer = DefaultDataBufferFactory().wrap(byteArrayOf(1, 2, 3))
        return mockk {
            every { headers() } returns headers
            every { content() } returns Flux.just(buffer)
        }
    }
}
