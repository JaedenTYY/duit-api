package com.duit.bill

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.receipt.ReceiptService
import com.duit.receipt.ReceiptUpload
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import com.duit.privacy.DeletionGuard

@Service
class BillSplitService(
    private val receiptService: ReceiptService,
    private val billRepository: BillRepository,
    private val billItemRepository: BillItemRepository,
    private val billParticipantRepository: BillParticipantRepository,
    private val billItemClaimRepository: BillItemClaimRepository,
    private val paymentQrProfileRepository: PaymentQrProfileRepository,
    private val paymentQrProfileService: PaymentQrProfileService,
    private val tokenService: BillTokenService,
    private val shareCalculator: BillShareCalculator,
    private val billPersistenceService: BillPersistenceService,
    private val deletionGuard: DeletionGuard
) {
    private val moneyScale = 4
    private val displayScale = 2
    private val roundingMode = RoundingMode.HALF_UP

    fun validateReceiptUpload(upload: ReceiptUpload) {
        receiptService.validateReceiptImage(upload.bytes, upload.contentType)
    }

    suspend fun createFromReceipt(ownerUserId: UUID, upload: ReceiptUpload): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val extraction = receiptService.processReceipt(
            ownerUserId,
            upload.bytes,
            upload.contentType
        )
        val receipt = extraction.extractedData
        if (receipt.lineItems.isEmpty()) {
            throw BillValidationException("Receipt must contain at least one line item")
        }

        val financials = try {
            val items = receipt.lineItems.mapIndexed { index, lineItem ->
                val quantity = FinancialDecimalPolicy.validateQuantity(
                    lineItem.qty.toBigDecimal(),
                    "lineItems[$index].quantity"
                )
                val unitPrice = FinancialDecimalPolicy.validateNonNegativeAmount(
                    lineItem.unitPrice.toBigDecimal(),
                    "lineItems[$index].unitPrice"
                )
                val lineTotal = FinancialDecimalPolicy.multiplyAmounts(
                    quantity,
                    unitPrice,
                    "lineItems[$index].lineTotal"
                )
                if (lineItem.name.isBlank()) {
                    throw BillValidationException("Receipt item name must not be blank")
                }
                DraftBillItem(lineItem.name.trim(), quantity, unitPrice, lineTotal)
            }
            val itemSubtotal = FinancialDecimalPolicy.sumAmounts(items.map { it.lineTotal }, "subtotal")
            val subtotal = receipt.subtotal?.toBigDecimal()?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "subtotal")
            } ?: itemSubtotal
            val taxAmount = receipt.tax?.toBigDecimal()?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "taxAmount")
            } ?: BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            val serviceCharge = receipt.serviceCharge?.toBigDecimal()?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "serviceCharge")
            } ?: BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            val totalAmount = FinancialDecimalPolicy.validateAmount(receipt.total.toBigDecimal(), "totalAmount")
            DraftBillFinancials(items, subtotal, taxAmount, serviceCharge, totalAmount)
        } catch (error: FinancialValidationException) {
            throw BillValidationException("Bill financial field ${error.field} is invalid: ${error.reason}")
        }
        val items = financials.items
        val subtotal = financials.subtotal
        val taxAmount = financials.taxAmount
        val serviceCharge = financials.serviceCharge
        val totalAmount = financials.totalAmount

        if (subtotal <= BigDecimal.ZERO) {
            throw BillValidationException("Bill subtotal must be greater than zero")
        }

        val selectedProfile = paymentQrProfileService.defaultOrSelectedProfile(ownerUserId, null)
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val draftBill = Bill(
                ownerUserId = ownerUserId,
                merchantName = receipt.merchantName?.trim(),
                shareToken = tokenService.newShareToken(),
                status = "active",
                currency = receipt.currency.uppercase(),
                subtotal = subtotal,
                taxAmount = taxAmount,
                serviceCharge = serviceCharge,
                totalAmount = totalAmount,
                expiresAt = Instant.now().plus(DEFAULT_EXPIRY),
                paymentQrProfileId = selectedProfile?.id
            )
        val persisted = billPersistenceService.persist(
            draftBill,
            items.map {
                NewBillItem(
                    name = it.name,
                    quantity = it.quantity,
                    unitPrice = it.unitPrice,
                    lineTotal = it.lineTotal
                )
            }
        )

        return persisted.bill.toOwnerResponse(persisted.items, selectedProfile, emptyList())
    }

    suspend fun getOwnerBill(ownerUserId: UUID, billId: UUID): BillResponse {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        val participants = participantResponses(bill, items)
        val qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findByIdAndUserId(it, ownerUserId) }
        return bill.toOwnerResponse(items, qrProfile, participants)
    }

    suspend fun getParticipants(ownerUserId: UUID, billId: UUID): List<BillParticipantResponse> {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        return participantResponses(bill, items)
    }

    @Transactional
    suspend fun markPaid(ownerUserId: UUID, billId: UUID, request: MarkPaidRequest): BillParticipantResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val participant = billParticipantRepository.findByIdAndBillId(request.participantId, billId)
            ?: throw ParticipantNotFoundException()
        val updated = billParticipantRepository.save(
            participant.copy(isPaid = request.isPaid, updatedAt = Instant.now())
        )
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(bill.id!!).toList()
        val claims = billItemClaimRepository.findByParticipantId(updated.id!!).toList()
        return updated.toResponse(claims, items.associateBy { it.id!! })
    }

    @Transactional
    suspend fun setPaymentQrProfile(
        ownerUserId: UUID,
        billId: UUID,
        request: BillPaymentQrProfileRequest
    ): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val qrProfile = request.paymentQrProfileId?.let {
            paymentQrProfileRepository.findByIdAndUserId(it, ownerUserId)
                ?: throw PaymentQrProfileNotFoundException()
        }
        val saved = billRepository.save(
            bill.copy(paymentQrProfileId = qrProfile?.id, updatedAt = Instant.now())
        )
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        val participants = participantResponses(saved, items)
        return saved.toOwnerResponse(items, qrProfile, participants)
    }

    suspend fun getGuestBill(shareToken: String): GuestBillResponse {
        val bill = activeGuestBill(shareToken)
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(requireNotNull(bill.id)).toList()
        val qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findById(it) }
        return bill.toGuestResponse(items, qrProfile)
    }

    @Transactional
    suspend fun joinGuestBill(shareToken: String, request: JoinBillRequest): JoinBillResponse {
        val bill = activeGuestBill(shareToken)
        val participant = billParticipantRepository.save(
            BillParticipant(
                billId = requireNotNull(bill.id),
                displayName = request.displayName.trim(),
                participantToken = tokenService.newParticipantToken()
            )
        )
        return JoinBillResponse(
            participantToken = participant.participantToken,
            summary = guestSummary(bill, participant)
        )
    }

    @Transactional
    suspend fun selectGuestItems(shareToken: String, request: SelectBillItemsRequest): GuestBillSummaryResponse {
        val bill = activeGuestBill(shareToken)
        val billId = requireNotNull(bill.id)
        val participant = billParticipantRepository.findByParticipantToken(request.participantToken)
            ?: throw ParticipantNotFoundException()
        if (participant.billId != billId) {
            throw ParticipantNotFoundException()
        }

        val billItems = billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        val itemById = billItems.associateBy { requireNotNull(it.id) }
        val requestedItemIds = request.itemIds.toSet()
        if (requestedItemIds.isEmpty()) {
            throw BillValidationException("At least one item must be selected")
        }
        if (!itemById.keys.containsAll(requestedItemIds)) {
            throw BillValidationException("Selected items must belong to this bill")
        }

        billItemClaimRepository.deleteByParticipantId(requireNotNull(participant.id))
        billItemClaimRepository.saveAll(
            requestedItemIds.map { itemId ->
                BillItemClaim(
                    participantId = participant.id,
                    billItemId = itemId,
                    billId = billId
                )
            }
        ).toList()

        recalculateBillAllocations(bill, billItems)
        val refreshed = billParticipantRepository.findById(participant.id)
            ?: throw ParticipantNotFoundException()
        return guestSummary(bill, refreshed)
    }

    suspend fun getGuestSummary(shareToken: String, participantToken: String): GuestBillSummaryResponse {
        val bill = activeGuestBill(shareToken)
        val participant = billParticipantRepository.findByParticipantToken(participantToken)
            ?: throw ParticipantNotFoundException()
        if (participant.billId != bill.id) {
            throw ParticipantNotFoundException()
        }
        return guestSummary(bill, participant)
    }

    private suspend fun activeGuestBill(shareToken: String): Bill {
        val bill = billRepository.findByShareToken(shareToken)
            ?: throw GuestBillNotFoundException()
        if (bill.expiresAt.isBefore(Instant.now()) || bill.status == "expired") {
            throw BillExpiredException()
        }
        if (bill.status !in setOf("active", "draft")) {
            throw GuestBillNotFoundException()
        }
        return bill
    }

    private suspend fun recalculateBillAllocations(bill: Bill, billItems: List<BillItem>) {
        val billId = requireNotNull(bill.id)
        val itemById = billItems.associateBy { requireNotNull(it.id) }
        val participants = billParticipantRepository.findByBillIdOrderByJoinedAtAsc(billId).toList()
        val claims = billItemClaimRepository.findByBillId(billId).toList()
        val claimCountByItem = claims.groupingBy { it.billItemId }.eachCount()

        val updatedClaims = claims.map { claim ->
            val item = itemById[claim.billItemId] ?: throw BillValidationException("Claimed item is no longer available")
            val claimantCount = claimCountByItem[claim.billItemId] ?: 1
            claim.copy(
                allocatedAmount = item.lineTotal.divide(BigDecimal(claimantCount), moneyScale, roundingMode)
            )
        }
        billItemClaimRepository.saveAll(updatedClaims).toList()

        val claimsByParticipant = updatedClaims.groupBy { it.participantId }
        val updatedParticipants = participants.map { participant ->
            val subtotalShare = claimsByParticipant[participant.id].orEmpty()
                .sumOf { it.allocatedAmount }
                .money()
            val share = shareCalculator.calculate(
                subtotalShare,
                bill.subtotal,
                bill.taxAmount,
                bill.serviceCharge
            )
            participant.copy(
                subtotalShare = share.subtotalShare,
                taxShare = share.taxShare,
                serviceChargeShare = share.serviceChargeShare,
                totalOwed = share.totalOwed,
                updatedAt = Instant.now()
            )
        }

        val allocatedTotal = updatedParticipants.sumOf { it.totalOwed }
        if (allocatedTotal > bill.totalAmount.setScale(displayScale, roundingMode)) {
            throw BillValidationException("Participant totals cannot exceed bill total")
        }

        updatedParticipants.forEach { billParticipantRepository.save(it) }
    }

    private suspend fun participantResponses(bill: Bill, items: List<BillItem>): List<BillParticipantResponse> {
        val billId = requireNotNull(bill.id)
        val itemById = items.associateBy { requireNotNull(it.id) }
        return billParticipantRepository.findByBillIdOrderByJoinedAtAsc(billId).toList().map { participant ->
            val claims = billItemClaimRepository.findByParticipantId(requireNotNull(participant.id)).toList()
            participant.toResponse(claims, itemById)
        }
    }

    private suspend fun guestSummary(bill: Bill, participant: BillParticipant): GuestBillSummaryResponse {
        val items = billItemRepository.findByBillIdOrderByCreatedAtAsc(requireNotNull(bill.id)).toList()
        val claims = billItemClaimRepository.findByParticipantId(requireNotNull(participant.id)).toList()
        val qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findById(it) }
        return participant.toGuestSummary(claims, items.associateBy { it.id!! }, bill.currency, qrProfile)
    }

    private fun BigDecimal.money(): BigDecimal = setScale(moneyScale, roundingMode)

    private data class DraftBillItem(
        val name: String,
        val quantity: BigDecimal,
        val unitPrice: BigDecimal,
        val lineTotal: BigDecimal
    )

    private data class DraftBillFinancials(
        val items: List<DraftBillItem>,
        val subtotal: BigDecimal,
        val taxAmount: BigDecimal,
        val serviceCharge: BigDecimal,
        val totalAmount: BigDecimal
    )

    private companion object {
        val DEFAULT_EXPIRY: Duration = Duration.ofDays(7)
    }
}

private fun Bill.toOwnerResponse(
    items: List<BillItem>,
    qrProfile: PaymentQrProfile?,
    participants: List<BillParticipantResponse>
) = BillResponse(
    id = requireNotNull(id),
    merchantName = merchantName,
    shareToken = shareToken,
    status = status,
    currency = currency,
    subtotal = subtotal.toPlainString(),
    taxAmount = taxAmount.toPlainString(),
    serviceCharge = serviceCharge.toPlainString(),
    totalAmount = totalAmount.toPlainString(),
    expiresAt = expiresAt,
    paymentQrProfile = qrProfile?.toResponse(),
    items = items.map { it.toResponse() },
    participants = participants
)

private fun Bill.toGuestResponse(items: List<BillItem>, qrProfile: PaymentQrProfile?) = GuestBillResponse(
    merchantName = merchantName,
    status = status,
    currency = currency,
    subtotal = subtotal.toPlainString(),
    taxAmount = taxAmount.toPlainString(),
    serviceCharge = serviceCharge.toPlainString(),
    totalAmount = totalAmount.toPlainString(),
    expiresAt = expiresAt,
    paymentQrProfile = qrProfile?.toGuestResponse(),
    items = items.map { it.toResponse() }
)

private fun BillItem.toResponse() = BillItemResponse(
    id = requireNotNull(id),
    name = name,
    quantity = quantity.toPlainString(),
    unitPrice = unitPrice.toPlainString(),
    lineTotal = lineTotal.toPlainString()
)

private fun BillParticipant.toResponse(
    claims: List<BillItemClaim>,
    itemById: Map<UUID, BillItem>
) = BillParticipantResponse(
    id = requireNotNull(id),
    displayName = displayName,
    subtotalShare = subtotalShare.toPlainString(),
    taxShare = taxShare.toPlainString(),
    serviceChargeShare = serviceChargeShare.toPlainString(),
    totalOwed = totalOwed.toPlainString(),
    isPaid = isPaid,
    joinedAt = joinedAt,
    updatedAt = updatedAt,
    selectedItems = claims.mapNotNull { claim ->
        val item = itemById[claim.billItemId] ?: return@mapNotNull null
        BillParticipantItemResponse(
            itemId = requireNotNull(item.id),
            itemName = item.name,
            allocatedAmount = claim.allocatedAmount.toPlainString()
        )
    }
)

private fun BillParticipant.toGuestSummary(
    claims: List<BillItemClaim>,
    itemById: Map<UUID, BillItem>,
    currency: String,
    qrProfile: PaymentQrProfile?
) = GuestBillSummaryResponse(
    displayName = displayName,
    currency = currency,
    subtotalShare = subtotalShare.toPlainString(),
    taxShare = taxShare.toPlainString(),
    serviceChargeShare = serviceChargeShare.toPlainString(),
    totalOwed = totalOwed.toPlainString(),
    isPaid = isPaid,
    paymentQrProfile = qrProfile?.toGuestResponse(),
    selectedItems = claims.mapNotNull { claim ->
        val item = itemById[claim.billItemId] ?: return@mapNotNull null
        BillParticipantItemResponse(
            itemId = requireNotNull(item.id),
            itemName = item.name,
            allocatedAmount = claim.allocatedAmount.toPlainString()
        )
    }
)
