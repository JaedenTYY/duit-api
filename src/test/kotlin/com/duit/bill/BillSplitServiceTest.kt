package com.duit.bill

import com.duit.privacy.grantedConsents
import com.duit.receipt.ExtractedReceiptData
import com.duit.receipt.AiExtractionService
import com.duit.receipt.LineItem
import com.duit.receipt.MockAiExtractionProvider
import com.duit.receipt.OcrService
import com.duit.receipt.ReceiptExtraction
import com.duit.receipt.ReceiptExtractionRepository
import com.duit.receipt.ReceiptExtractionResponse
import com.duit.receipt.ExtractedReceiptDataResponse
import com.duit.receipt.LineItemResponse
import com.duit.receipt.ReceiptService
import com.duit.receipt.ReceiptUpload
import com.duit.receipt.MockOcrProvider
import com.duit.receipt.toResponse
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import reactor.core.publisher.Mono
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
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
    private val billPersistenceService = BillPersistenceService(billRepository, billItemRepository)
    private val deletionGuard = mockk<com.duit.privacy.DeletionGuard>(relaxed = true)
    private val billIntegrityRepository = mockk<BillIntegrityRepository>()
    private val transactions = mockk<com.duit.transaction.TransactionService>()
    private val service = newService(Duration.ofHours(1))

    private fun newService(guestLinkTtl: Duration) = BillSplitService(
        receiptService,
        billRepository,
        billItemRepository,
        participantRepository,
        claimRepository,
        qrRepository,
        qrService,
        tokenService,
        BillAllocationCalculator(),
        billPersistenceService,
        deletionGuard,
        billIntegrityRepository,
        transactions,
        mockk(),
        guestLinkTtl
    )

    init {
        coEvery { billIntegrityRepository.currentTimestamp() } returns Instant.parse("2026-01-01T00:00:00Z")
        every { participantRepository.findByBillIdOrderByJoinedAtAsc(any()) } returns flowOf()
        every { claimRepository.findByBillId(any()) } returns flowOf()
    }

    @Test
    fun `guest link lifetime must be between five minutes and seven days`() {
        listOf(Duration.ofSeconds(299), Duration.ofDays(7).plusSeconds(1)).forEach {
            assertThrows(IllegalArgumentException::class.java) { newService(it) }
        }
        newService(Duration.ofMinutes(5))
        newService(Duration.ofDays(7))
    }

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
        val savedAt = mutableListOf<Instant>()
        every { billItemRepository.saveAll(any<Iterable<BillItem>>()) } answers {
            flowOf(
                *firstArg<Iterable<BillItem>>()
                    .onEach { savedAt += it.createdAt.truncatedTo(ChronoUnit.MICROS) }
                    .map { it.copy(id = UUID.randomUUID()) }
                    .toList()
                    .toTypedArray()
            )
        }

        val before = Instant.now()
        val response = service.createFromReceipt(ownerId, imageUpload())

        assertTrue(response.expiresAt in before.plusSeconds(3600)..Instant.now().plusSeconds(3600))
        assertEquals(billId, response.id)
        assertEquals("share-token", response.shareToken)
        assertEquals("Kedai Makan", response.merchantName)
        assertEquals("100.0000", response.subtotal)
        assertEquals("10.0000", response.taxAmount)
        assertEquals("110.0000", response.totalAmount)
        assertEquals(2, response.items.size)
        // Still in the receipt's order when read back from Postgres, which keeps microseconds.
        assertEquals(savedAt.distinct().sorted(), savedAt)
    }

    @Test
    fun `expired link rotation is owner scoped and retry reuses the new link without changing allocation`() = runBlocking {
        val owner = UUID.randomUUID()
        val billId = UUID.randomUUID()
        val now = Instant.parse("2026-01-01T00:00:00Z")
        var saved = Bill(
            id = billId,
            ownerUserId = owner,
            shareToken = "old-link",
            merchantName = null,
            status = "expired",
            currency = "MYR",
            subtotal = BigDecimal("10.00"),
            taxAmount = BigDecimal.ZERO,
            serviceCharge = BigDecimal.ZERO,
            totalAmount = BigDecimal("10.00"),
            expiresAt = now,
            allocationVersion = 3
        )
        coEvery { billRepository.lockByIdAndOwnerUserId(billId, owner) } answers { saved }
        coEvery { billRepository.findByIdAndOwnerUserId(billId, owner) } answers { saved }
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf()
        every { tokenService.newShareToken() } returns "new-link"
        coEvery { billRepository.save(any()) } answers { firstArg<Bill>().also { saved = it } }

        val renewed = service.renewGuestLink(owner, billId)
        val repeated = service.renewGuestLink(owner, billId)
        assertEquals("new-link", renewed.shareToken)
        assertEquals(renewed, repeated)
        assertEquals(3L, repeated.allocationVersion)
        assertEquals(now.plusSeconds(3600), repeated.expiresAt)
        coVerify(exactly = 1) { billRepository.save(any()) }

        val otherUser = UUID.randomUUID()
        coEvery { billRepository.lockByIdAndOwnerUserId(billId, otherUser) } returns null
        assertThrows(BillNotFoundException::class.java) { runBlocking { service.renewGuestLink(otherUser, billId) } }
    }

    @Test
    fun `recorded expense split is scoped to its owner and does not create a new expense`() = runBlocking {
        val owner = UUID.randomUUID()
        val transactionId = UUID.randomUUID()
        val billId = UUID.randomUUID()
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val transaction = com.duit.transaction.Transaction(
            id = transactionId,
            userId = owner,
            amount = BigDecimal("12.3400"),
            currency = "MYR",
            amountMyr = BigDecimal("12.3400"),
            fxRate = BigDecimal.ONE,
            merchantId = null,
            categoryId = null,
            description = "Dinner",
            occurredAt = now
        )
        every { receiptService.lockTransactionReceiptForSplit(any(), transactionId) } returns Mono.empty()
        every { transactions.lockForBillSplit(owner, transactionId) } returns Mono.just(transaction)
        coEvery { billRepository.findByOwnerUserIdAndSourceTransactionId(owner, transactionId) } returns null
        coEvery { qrService.defaultOrSelectedProfile(owner, null) } returns null
        every { tokenService.newShareToken() } returns "new-source-link"
        coEvery { billRepository.save(any()) } answers { firstArg<Bill>().copy(id = billId) }
        every { billItemRepository.saveAll(any<Iterable<BillItem>>()) } answers {
            flowOf(firstArg<Iterable<BillItem>>().single().copy(id = UUID.randomUUID()))
        }

        val split = service.createFromRecordedTransaction(owner, transactionId)
        assertEquals("12.3400", split.totalAmount)
        assertEquals(transactionId, split.sourceTransactionId)
        assertEquals("Dinner", split.items.single().name)
        coVerify(exactly = 1) {
            billRepository.save(match { it.sourceTransactionOccurredAt == now && it.ownerUserId == owner })
        }
        val other = UUID.randomUUID()
        every { transactions.lockForBillSplit(other, transactionId) } returns Mono.empty()
        assertThrows(BillNotFoundException::class.java) {
            runBlocking { service.createFromRecordedTransaction(other, transactionId) }
        }
    }

    @Test
    fun `reviewed receipt keeps corrected lines and exact total without confirming a transaction`() = runBlocking {
        val owner = UUID.randomUUID()
        val receiptId = UUID.randomUUID()
        val billId = UUID.randomUUID()
        val raw = ReceiptExtraction(
            id = receiptId,
            userId = owner,
            rawOcrText = "",
            extractedData = io.r2dbc.postgresql.codec.Json.of("{}"),
            confidence = "high"
        )
        every { receiptService.lockReceiptForSplit(owner, receiptId) } returns Mono.just(raw)
        coEvery { billRepository.findByOwnerUserIdAndSourceReceiptId(owner, receiptId) } returns null
        coEvery { qrService.defaultOrSelectedProfile(owner, null) } returns null
        every { tokenService.newShareToken() } returns "reviewed-link"
        coEvery { billRepository.save(any()) } answers { firstArg<Bill>().copy(id = billId) }
        every { billItemRepository.saveAll(any<Iterable<BillItem>>()) } answers {
            flowOf(firstArg<Iterable<BillItem>>().single().copy(id = UUID.randomUUID()))
        }
        val edited = ReviewedBillRequest(receiptId, "Dining", "MYR", "10.00", "0.60", "1.00", "11.60",
            listOf(ReviewedBillItem("Corrected item", "2", "5.00")))

        val split = service.createFromReviewedReceipt(owner, edited)
        assertEquals(receiptId, split.sourceReceiptId)
        assertEquals(null, split.sourceTransactionId)
        assertEquals("11.6000", split.totalAmount)
        assertEquals("10.0000", split.items.single().lineTotal)
        assertEquals("Corrected item", split.items.single().name)
    }

    @Test
    fun `test OCR and AI fixtures create bill from uploaded receipt file`() = runBlocking {
        val ownerId = UUID.randomUUID()
        val billId = UUID.randomUUID()
        val extractionRepository = mockk<ReceiptExtractionRepository>()
        val receiptItemRepository = mockk<com.duit.receipt.ReceiptItemRepository>()
        val aiExtractionService = AiExtractionService(
            providers = listOf(MockAiExtractionProvider()),
            configuredProvider = "mock"
        )
        val mockOcrService = OcrService(
            providers = listOf(MockOcrProvider()),
            configuredProvider = "mock"
        )
        val mockCategoryResolutionService = mockk<com.duit.merchant.MerchantCategoryResolutionService>()
        val mockReceiptService = ReceiptService(
            ocrService = mockOcrService,
            aiExtractionService = aiExtractionService,
            receiptExtractionRepository = extractionRepository,
            receiptPersistenceService = com.duit.receipt.ReceiptPersistenceService(
                extractionRepository,
                receiptItemRepository,
                jacksonObjectMapper()
            ),
            receiptIntegrityRepository = mockk(),
            categoryService = mockk(),
            categoryResolutionService = mockCategoryResolutionService,
            transactionService = mockk(),
            deletionGuard = mockk(relaxed = true),
            consents = grantedConsents()
        )
        coEvery {
            mockCategoryResolutionService.resolveByMerchantName(
                any(),
                any(),
                com.duit.merchant.SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
            )
        } returns com.duit.merchant.CategorisationResult(
            merchantId = null,
            merchantName = "mock",
            categoryId = null,
            source = com.duit.merchant.CategorisationSource.NONE,
            personalised = false
        )
        val service = BillSplitService(
            mockReceiptService,
            billRepository,
            billItemRepository,
            participantRepository,
            claimRepository,
            qrRepository,
            qrService,
            tokenService,
            BillAllocationCalculator(),
            billPersistenceService,
            deletionGuard,
            billIntegrityRepository,
            mockk(),
            mockk(),
            Duration.ofDays(7)
        )

        coEvery { extractionRepository.save(any()) } answers {
            firstArg<ReceiptExtraction>().copy(id = UUID.randomUUID())
        }
        coEvery { extractionRepository.countByUserIdAndImageHash(ownerId, any()) } returns 1
        every { receiptItemRepository.saveAll(any<Iterable<com.duit.receipt.ReceiptItem>>()) } returns flowOf()
        coEvery { qrService.defaultOrSelectedProfile(ownerId, null) } returns null
        every { tokenService.newShareToken() } returns "mock-share-token"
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

        val response = service.createFromReceipt(ownerId, imageUpload())

        assertEquals(billId, response.id)
        assertEquals("Drip & Brew Cafe", response.merchantName)
        assertEquals("MYR", response.currency)
        assertEquals("60.0000", response.subtotal)
        assertEquals("6.0000", response.serviceCharge)
        assertEquals("3.9600", response.taxAmount)
        assertEquals("69.9600", response.totalAmount)
        assertEquals(listOf("Latte", "Iced Matcha", "Chicken Sandwich", "Burnt Cheesecake"), response.items.map { it.name })
    }

    @Test
    fun `rejects unrepresentable receipt item line total before bill persistence`() {
        val ownerId = UUID.randomUUID()
        coEvery { receiptService.processReceipt(ownerId, any(), MediaType.IMAGE_JPEG_VALUE) } returns receiptResponse(
            lineItems = listOf(
                LineItemResponse("Overflow", "10000000.0000", "10.0000", "100000000.0000")
            ),
            subtotal = "99999999.9999",
            total = "99999999.9999"
        )

        assertThrows(BillValidationException::class.java) {
            runBlocking { service.createFromReceipt(ownerId, imageUpload()) }
        }

        coVerify(exactly = 0) { billRepository.save(any()) }
    }

    @Test
    fun `rejects unrepresentable fallback item subtotal before bill persistence`() {
        val ownerId = UUID.randomUUID()
        coEvery { receiptService.processReceipt(ownerId, any(), MediaType.IMAGE_JPEG_VALUE) } returns receiptResponse(
            lineItems = listOf(
                LineItemResponse("First", "1.0000", "60000000.0000", "60000000.0000"),
                LineItemResponse("Second", "1.0000", "60000000.0000", "60000000.0000")
            ),
            subtotal = null,
            total = "99999999.9999"
        )

        assertThrows(BillValidationException::class.java) {
            runBlocking { service.createFromReceipt(ownerId, imageUpload()) }
        }

        coVerify(exactly = 0) { billRepository.save(any()) }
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
        var savedParticipant: BillParticipant? = null
        coEvery { billRepository.lockByShareToken("valid") } returns bill
        coEvery { billIntegrityRepository.currentTimestamp() } returns Instant.now()
        coEvery { participantRepository.findByBillIdAndJoinKeyHash(billId, any()) } returns null
        every { tokenService.newParticipantToken() } returns "participant-token"
        coEvery { participantRepository.save(any()) } answers {
            firstArg<BillParticipant>().copy(id = participantId).also { savedParticipant = it }
        }
        every { claimRepository.saveAll(any<Iterable<BillItemClaim>>()) } answers { flowOf() }
        every { participantRepository.saveAll(any<Iterable<BillParticipant>>()) } answers {
            flowOf(*firstArg<Iterable<BillParticipant>>().toList().toTypedArray())
        }
        coEvery { billRepository.save(any()) } answers { firstArg() }
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf(item(billId))
        every { participantRepository.findByBillIdOrderByJoinedAtAsc(billId) } answers {
            savedParticipant?.let { flowOf(it) } ?: flowOf()
        }
        every { claimRepository.findByBillId(billId) } returns flowOf()

        val response = service.joinGuestBill("valid", JoinBillRequest(displayName = "Ali"), "join-key")

        assertEquals("participant-token", response.participantToken)
        assertEquals("Ali", response.summary.displayName)
        assertEquals("0.0000", response.summary.totalOwed)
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

        coEvery { billRepository.lockByShareToken("valid") } returns bill
        coEvery { billRepository.findById(billId) } returns bill.copy(allocationVersion = 1)
        coEvery { billIntegrityRepository.currentTimestamp() } returns Instant.now()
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
        every { participantRepository.saveAll(any<Iterable<BillParticipant>>()) } answers {
            val incoming = firstArg<Iterable<BillParticipant>>().toList()
            savedParticipant = incoming.single()
            flowOf(*incoming.toTypedArray())
        }
        coEvery { participantRepository.findById(participantId) } answers { savedParticipant }
        coEvery { billRepository.save(any()) } answers { firstArg() }
        every { claimRepository.findByParticipantId(participantId) } answers { flowOf(*claims.toTypedArray()) }

        val response = service.selectGuestItems(
            "valid",
            SelectBillItemsRequest(
                participantToken = "participant-token",
                itemIds = listOf(secondItem.id!!),
                expectedAllocationVersion = bill.allocationVersion
            )
        )

        assertEquals("40.0000", response.subtotalShare)
        assertEquals("4.0000", response.taxShare)
        assertEquals("2.0000", response.serviceChargeShare)
        assertEquals("46.0000", response.totalOwed)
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
            billId = billId,
            participantId = participantId,
            billItemId = selectedItem.id!!,
            allocatedAmount = BigDecimal("40.00")
        )

        coEvery { billRepository.findByIdAndOwnerUserId(billId, ownerId) } returns bill
        every { billItemRepository.findByBillIdOrderByCreatedAtAsc(billId) } returns flowOf(selectedItem)
        every { participantRepository.findByBillIdOrderByJoinedAtAsc(billId) } returns flowOf(participant)
        every { claimRepository.findByParticipantId(participantId) } returns flowOf(claim)
        every { claimRepository.findByBillId(billId) } returns flowOf(claim)
        coEvery { participantRepository.findByIdAndBillId(participantId, billId) } returns participant
        coEvery { billRepository.lockByIdAndOwnerUserId(billId, ownerId) } returns bill
        coEvery { billIntegrityRepository.currentTimestamp() } returns Instant.now()
        coEvery { billRepository.save(any()) } answers { firstArg() }
        every { claimRepository.saveAll(any<Iterable<BillItemClaim>>()) } answers {
            flowOf(*firstArg<Iterable<BillItemClaim>>().toList().toTypedArray())
        }
        every { participantRepository.saveAll(any<Iterable<BillParticipant>>()) } answers {
            flowOf(*firstArg<Iterable<BillParticipant>>().toList().toTypedArray())
        }
        coEvery { participantRepository.findById(participantId) } answers {
            participant.copy(
                isPaid = true,
                paidAmount = BigDecimal("46.0000"),
                paidAllocationVersion = bill.allocationVersion + 1
            )
        }

        val participants = service.getParticipants(ownerId, billId)
        val paid = service.markPaid(ownerId, billId, MarkPaidRequest(participantId, true, bill.allocationVersion))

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
                LineItem(name = "Nasi Lemak", qty = BigDecimal.ONE, unitPrice = BigDecimal("60.00")),
                LineItem(name = "Teh Tarik", qty = BigDecimal.ONE, unitPrice = BigDecimal("40.00"))
            ),
            subtotal = BigDecimal("100.00"),
            tax = BigDecimal("10.00"),
            total = BigDecimal("110.00"),
            paymentMethod = "card",
            confidence = "high"
        ).toResponse(),
        rawOcrText = "receipt text",
        confidence = "high"
    )

    private fun receiptResponse(
        lineItems: List<LineItemResponse>,
        subtotal: String?,
        total: String
    ) = ReceiptExtractionResponse(
        extractionId = UUID.randomUUID(),
        extractedData = ExtractedReceiptDataResponse(
            merchantName = "Kedai Makan",
            merchantCategoryHint = "Food",
            date = "2026-07-08",
            currency = "MYR",
            lineItems = lineItems,
            subtotal = subtotal,
            serviceCharge = null,
            tax = null,
            discountAmount = null,
            total = total,
            paymentMethod = "card",
            confidence = "high",
            fieldsNeedingReview = emptyList()
        ),
        rawOcrText = "receipt text",
        confidence = "high"
    )

    private fun bill(
        id: UUID = UUID.randomUUID(),
        ownerUserId: UUID = UUID.randomUUID(),
        expiresAt: Instant = Instant.now().plusSeconds(3600),
        allocationVersion: Long = 1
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
        expiresAt = expiresAt,
        allocationVersion = allocationVersion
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

    private fun imageUpload() = ReceiptUpload(
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()),
        MediaType.IMAGE_JPEG_VALUE
    )
}
