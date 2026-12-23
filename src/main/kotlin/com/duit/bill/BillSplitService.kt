package com.duit.bill

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.SupportedCurrency
import com.duit.integrity.InvalidIdempotencyKeyException
import com.duit.privacy.DeletionGuard
import com.duit.receipt.ReceiptService
import com.duit.receipt.ReceiptUpload
import com.duit.transaction.CreateTransactionRequest
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionService
import com.duit.transaction.UpdateTransactionRequest
import com.duit.user.UserDirectory
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.flow.toList
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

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
    private val allocationCalculator: BillAllocationCalculator,
    private val billPersistenceService: BillPersistenceService,
    private val deletionGuard: DeletionGuard,
    private val billIntegrityRepository: BillIntegrityRepository,
    private val transactions: TransactionService,
    private val userDirectory: UserDirectory,
    @param:Value("\${app.bill.guest-link-ttl:7d}") private val guestLinkTtl: Duration
) {
    init {
        require(guestLinkTtl in Duration.ofMinutes(5)..Duration.ofDays(7)) {
            "app.bill.guest-link-ttl must be between 5 minutes and 7 days"
        }
    }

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

        val currency = try {
            SupportedCurrency.parse(receipt.currency)
        } catch (error: FinancialValidationException) {
            throw BillValidationException("Bill currency is invalid: ${error.reason}")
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
            } ?: zeroAmount()
            val serviceCharge = receipt.serviceCharge?.toBigDecimal()?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "serviceCharge")
            } ?: zeroAmount()
            val totalAmount = FinancialDecimalPolicy.validateAmount(receipt.total.toBigDecimal(), "totalAmount")
            DraftBillFinancials(items, subtotal, taxAmount, serviceCharge, totalAmount)
        } catch (error: FinancialValidationException) {
            throw BillValidationException("Bill financial field ${error.field} is invalid: ${error.reason}")
        }

        return createBill(ownerUserId, receipt.merchantName, currency, financials, extraction.extractionId)
    }

    @Transactional
    suspend fun createFromRecordedTransaction(owner: UUID, transactionId: UUID): BillResponse {
        deletionGuard.ensureActiveSuspend(owner)
        // Match receipt confirmation's lock ordering when the expense has a receipt.
        val receipt = receiptService.lockTransactionReceiptForSplit(owner, transactionId).awaitSingleOrNull()
        val transaction = transactions.lockForBillSplit(owner, transactionId).awaitSingleOrNull()
            ?: throw BillNotFoundException()
        val existing = billRepository.findByOwnerUserIdAndSourceTransactionId(owner, transactionId)
            ?: receipt?.id?.let { billRepository.findByOwnerUserIdAndSourceReceiptId(owner, it) }
        if (existing != null) {
            val id = requireNotNull(existing.id)
            val locked = billRepository.lockByIdAndOwnerUserId(id, owner) ?: throw BillNotFoundException()
            if (locked.sourceTransactionId == null) {
                if (locked.currency != transaction.currency || locked.totalAmount.compareTo(transaction.amount) != 0) {
                    throw BillValidationException("The existing receipt split does not match the recorded transaction")
                }
                billRepository.save(locked.copy(
                    sourceTransactionId = transactionId,
                    sourceTransactionOccurredAt = transaction.occurredAt
                ))
            }
            return getOwnerBill(owner, id)
        }
        val confirmedItems = receipt?.id?.let { receiptService.receiptItemsForSplit(it).collectList().awaitSingle() }.orEmpty()
        val items = confirmedItems.map { DraftBillItem(it.name, it.quantity, it.unitPrice, it.lineTotal) }
            .ifEmpty { listOf(DraftBillItem(
                transaction.description?.trim()?.takeIf { it.isNotEmpty() } ?: "Recorded expense",
                BigDecimal.ONE, transaction.amount, transaction.amount
            )) }
        val subtotal = FinancialDecimalPolicy.sumAmounts(items.map { it.lineTotal }, "subtotal")
        val financials = DraftBillFinancials(items, subtotal, zeroAmount(), zeroAmount(), transaction.amount)
        // Friends see this name on the link, and on the expense if they record their share.
        val merchantName = transactions.getTransactionForSourceReference(owner, transactionId, transaction.occurredAt).merchantName
        return createBill(owner, merchantName, SupportedCurrency.parse(transaction.currency), financials, receipt?.id, transaction)
    }

    @Transactional
    suspend fun createFromReviewedReceipt(owner: UUID, request: ReviewedBillRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(owner)
        val extraction = receiptService.lockReceiptForSplit(owner, request.extractionId).awaitSingleOrNull()
            ?: throw BillNotFoundException()
        if (extraction.status !in setOf("pending", "confirmed")) {
            throw BillValidationException("Only a pending or confirmed receipt can be used to create a split")
        }
        val linked = extraction.transactionId?.let {
            transactions.lockForBillSplit(owner, it).awaitSingleOrNull() ?: throw BillNotFoundException()
        }
        val existing = billRepository.findByOwnerUserIdAndSourceReceiptId(owner, request.extractionId)
            ?: linked?.id?.let { billRepository.findByOwnerUserIdAndSourceTransactionId(owner, it) }
        if (existing != null) return getOwnerBill(owner, requireNotNull(existing.id))
        val currency = SupportedCurrency.parse(request.currency)
        val items = request.items.mapIndexed { index, item ->
            val quantity = FinancialDecimalPolicy.parseAmount(item.quantity, "items[$index].quantity")
            val unitPrice = FinancialDecimalPolicy.validateNonNegativeAmount(
                item.unitPrice.toBigDecimal(), "items[$index].unitPrice"
            )
            DraftBillItem(
                item.name.trim(), quantity, unitPrice,
                FinancialDecimalPolicy.multiplyAmounts(quantity, unitPrice, "items[$index].lineTotal")
            )
        }
        val total = FinancialDecimalPolicy.parseAmount(request.total, "total")
        if (linked != null && (currency.name != linked.currency || total.compareTo(linked.amount) != 0)) {
            throw BillValidationException("The reviewed total and currency must match the recorded transaction")
        }
        val financials = DraftBillFinancials(
            items,
            FinancialDecimalPolicy.validateNonNegativeAmount(request.subtotal.toBigDecimal(), "subtotal"),
            FinancialDecimalPolicy.validateNonNegativeAmount(request.tax.toBigDecimal(), "tax"),
            FinancialDecimalPolicy.validateNonNegativeAmount(request.serviceCharge.toBigDecimal(), "serviceCharge"),
            total
        )
        return createBill(owner, request.merchantName, currency, financials, request.extractionId, linked)
    }

    private suspend fun createBill(
        ownerUserId: UUID,
        merchantName: String?,
        currency: SupportedCurrency,
        financials: DraftBillFinancials,
        receiptId: UUID?,
        transaction: Transaction? = null
    ): BillResponse {
        validatePayableBasis(currency, financials)
        val selectedProfile = paymentQrProfileService.defaultOrSelectedProfile(ownerUserId, null)
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val draftBill = Bill(
            ownerUserId = ownerUserId,
            merchantName = merchantName?.trim()?.takeIf { it.isNotBlank() },
            shareToken = tokenService.newShareToken(),
            status = "active",
            currency = currency.name,
            subtotal = financials.subtotal,
            taxAmount = financials.taxAmount,
            serviceCharge = financials.serviceCharge,
            totalAmount = financials.totalAmount,
            expiresAt = Instant.now().plus(guestLinkTtl),
            paymentQrProfileId = selectedProfile?.id,
            allocationVersion = INITIAL_ALLOCATION_VERSION,
            sourceReceiptId = receiptId,
            sourceTransactionId = transaction?.id,
            sourceTransactionOccurredAt = transaction?.occurredAt
        )
        val persisted = billPersistenceService.persist(
            draftBill,
            financials.items.map {
                NewBillItem(
                    name = it.name,
                    quantity = it.quantity,
                    unitPrice = it.unitPrice,
                    lineTotal = it.lineTotal
                )
            }
        )

        val snapshot = snapshot(persisted.bill, persisted.items)
        return persisted.bill.toOwnerResponse(
            allocation = snapshot.allocation,
            items = persisted.items,
            qrProfile = selectedProfile,
            participants = emptyList()
        )
    }

    suspend fun listOwnerBills(ownerUserId: UUID): List<BillSummaryResponse> =
        billIntegrityRepository.ownerHistory(ownerUserId).toList()

    suspend fun getOwnerBill(ownerUserId: UUID, billId: UUID): BillResponse {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val snapshot = snapshot(bill)
        val qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findByIdAndUserId(it, ownerUserId) }
        return bill.toOwnerResponse(
            allocation = snapshot.allocation,
            items = snapshot.items,
            qrProfile = qrProfile,
            participants = participantResponses(snapshot)
        )
    }

    suspend fun getParticipants(ownerUserId: UUID, billId: UUID): List<BillParticipantResponse> {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        return participantResponses(snapshot(bill))
    }

    @Transactional
    suspend fun renewGuestLink(ownerUserId: UUID, billId: UUID): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        val now = billIntegrityRepository.currentTimestamp()
        // Returning the existing active link makes retries safe without changing allocation versions.
        if (bill.status == "expired" || bill.expiresAt <= now) {
            billRepository.save(
                bill.copy(
                    shareToken = tokenService.newShareToken(),
                    status = "active",
                    expiresAt = now.plus(guestLinkTtl),
                    updatedAt = now
                )
            )
        }
        return getOwnerBill(ownerUserId, billId)
    }

    @Transactional
    suspend fun markPaid(ownerUserId: UUID, billId: UUID, request: MarkPaidRequest): BillParticipantResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        // shortcut: group repayments go through settle-up; recording them per payment arrives with A3.
        if (bill.groupId != null) throw BillValidationException("Group bills are settled on the group")
        val participant = billParticipantRepository.findByIdAndBillId(request.participantId, billId)
            ?: throw ParticipantNotFoundException()
        if (participant.linkedUserId == ownerUserId) throw BillValidationException("This is your own share, so there is nothing to pay back")
        if (participant.isPaid == request.isPaid) {
            return participant.toResponse(snapshot(bill))
        }
        ensureExpectedVersion(bill, request.expectedAllocationVersion)
        val currentSnapshot = snapshot(bill)
        val legacyPreparation = prepareLegacyAllocationIfRequired(bill, currentSnapshot)
        val nextVersion = nextAllocationVersion(bill)
        val now = billIntegrityRepository.currentTimestamp()
        val participantAllocation = legacyPreparation.snapshot.allocation.participants[request.participantId]
            ?: BillParticipantAllocation(zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount())
        val updatedParticipant = if (request.isPaid) {
            if (participantAllocation.totalOwed.signum() <= 0) {
                throw BillValidationException("Participant total owed must be greater than zero before marking paid")
            }
            participant.copy(
                isPaid = true,
                paidAt = now,
                paidAmount = participantAllocation.totalOwed,
                paidAllocationVersion = nextVersion,
                updatedAt = now
            )
        } else {
            participant.copy(
                isPaid = false,
                paidAt = null,
                paidAmount = null,
                paidAllocationVersion = null,
                updatedAt = now
            )
        }
        persistAllocationRows(
            participants = legacyPreparation.snapshot.participants.map {
                if (it.id == request.participantId) updatedParticipant else it
            },
            candidateClaims = legacyPreparation.snapshot.claims,
            allocation = legacyPreparation.snapshot.allocation,
            now = now
        )
        val savedBill = billRepository.save(bill.copy(allocationVersion = nextVersion, updatedAt = now))
        val savedParticipant = billParticipantRepository.findById(request.participantId)
            ?: throw ParticipantNotFoundException()
        return savedParticipant.toResponse(snapshot(savedBill))
    }

    @Transactional
    suspend fun setPaymentQrProfile(
        ownerUserId: UUID,
        billId: UUID,
        request: BillPaymentQrProfileRequest
    ): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        val qrProfile = request.paymentQrProfileId?.let {
            paymentQrProfileRepository.findByIdAndUserId(it, ownerUserId)
                ?: throw PaymentQrProfileNotFoundException()
        }
        if (bill.paymentQrProfileId == qrProfile?.id) {
            val snapshot = snapshot(bill)
            return bill.toOwnerResponse(snapshot.allocation, snapshot.items, qrProfile, participantResponses(snapshot))
        }
        ensureExpectedVersion(bill, request.expectedAllocationVersion)
        val currentSnapshot = snapshot(bill)
        val legacyPreparation = prepareLegacyAllocationIfRequired(bill, currentSnapshot)
        val now = billIntegrityRepository.currentTimestamp()
        persistAllocationRows(
            participants = legacyPreparation.snapshot.participants,
            candidateClaims = legacyPreparation.snapshot.claims,
            allocation = legacyPreparation.snapshot.allocation,
            now = now
        )
        val saved = billRepository.save(
            bill.copy(
                paymentQrProfileId = qrProfile?.id,
                allocationVersion = nextAllocationVersion(bill),
                updatedAt = now
            )
        )
        val snapshot = snapshot(saved)
        return saved.toOwnerResponse(snapshot.allocation, snapshot.items, qrProfile, participantResponses(snapshot))
    }

    /** Takes [SetBillDiscountRequest.discountAmount] off the whole bill, so the total is what was really paid. */
    @Transactional
    suspend fun setDiscount(ownerUserId: UUID, billId: UUID, request: SetBillDiscountRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val discount = FinancialDecimalPolicy.validateNonNegativeAmount(request.discountAmount.toBigDecimal(), "discountAmount")
        val unlocked = billRepository.findByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        // Same lock order as creating a split: receipt, expense, then bill.
        val receiptExpenseId = unlocked.sourceReceiptId?.let {
            receiptService.lockReceiptForSplit(ownerUserId, it).awaitSingleOrNull()?.transactionId
        }
        val expense = (unlocked.sourceTransactionId ?: receiptExpenseId)?.let {
            transactions.lockForBillSplit(ownerUserId, it).awaitSingleOrNull()
        }
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        if (bill.discountAmount.compareTo(discount) == 0) return getOwnerBill(ownerUserId, billId)
        ensureExpectedVersion(bill, request.expectedAllocationVersion)
        if (discount.stripTrailingZeros().scale() > SupportedCurrency.parse(bill.currency).displayScale) {
            throw BillValidationException("The discount has too many decimal places for ${bill.currency}")
        }
        val total = bill.totalAmount + bill.discountAmount - discount
        if (total.signum() <= 0) throw BillValidationException("The discount must be less than the bill total")

        val current = snapshot(bill)
        prepareLegacyAllocationIfRequired(bill, current)
        val discounted = bill.copy(totalAmount = total, discountAmount = discount)
        val allocation = calculateCandidate(current.copy(bill = discounted), current.claims)
        validatePaidFreeze(current, allocation, current.claims)
        persistAllocations(discounted, current, current.claims, allocation, nextAllocationVersion(bill))
        // The recorded expense is what you paid, so it follows the bill unless you already changed it yourself.
        if (expense != null && expense.currency == bill.currency && expense.amount.compareTo(bill.totalAmount) == 0) {
            transactions.updateTransaction(
                ownerUserId,
                requireNotNull(expense.id),
                UpdateTransactionRequest(expectedVersion = expense.version, amount = total.toPlainString())
            )
        }
        return getOwnerBill(ownerUserId, billId)
    }

    suspend fun getGuestBill(shareToken: String): GuestBillResponse {
        val bill = activeGuestBill(shareToken)
        val snapshot = snapshot(bill)
        val qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findById(it) }
        return bill.toGuestResponse(snapshot.allocation, snapshot.items, qrProfile)
    }

    @Transactional
    suspend fun joinGuestBill(shareToken: String, request: JoinBillRequest, idempotencyKey: String): JoinBillResponse {
        val bill = billRepository.lockByShareToken(shareToken)
            ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        // Group members join once through the group link; a stray guest here would break settle-up.
        if (bill.groupId != null) throw BillValidationException("Join this bill through its group link")
        val billId = requireNotNull(bill.id)
        val displayName = request.displayName.trim()
        if (displayName.isBlank()) throw BillValidationException("Participant display name must not be blank")
        val keyHash = hashJoinKey(idempotencyKey)
        val requestHash = hashJoinRequest(displayName)
        val existing = billParticipantRepository.findByBillIdAndJoinKeyHash(billId, keyHash)
        if (existing != null) {
            if (existing.joinRequestHash != requestHash) throw BillJoinIdempotencyConflictException()
            return JoinBillResponse(
                participantToken = existing.participantToken,
                summary = guestSummary(bill, existing)
            )
        }

        val (savedBill, participant) = addParticipant(
            bill,
            BillParticipant(
                billId = billId,
                displayName = displayName,
                participantToken = tokenService.newParticipantToken(),
                joinKeyHash = keyHash,
                joinRequestHash = requestHash
            )
        )
        return JoinBillResponse(
            participantToken = participant.participantToken,
            summary = guestSummary(savedBill, participant)
        )
    }

    /** Joins as the signed-in user under their account name. Joining again returns the same place on the bill. */
    @Transactional
    suspend fun joinAsUser(userId: UUID, shareToken: String): JoinBillResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val bill = billRepository.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val billId = requireNotNull(bill.id)
        billParticipantRepository.findByBillIdAndLinkedUserId(billId, userId)?.let {
            return JoinBillResponse(it.participantToken, guestSummary(bill, it))
        }
        if (bill.groupId != null) throw BillValidationException("Join this bill through its group link")
        val (savedBill, participant) = addParticipant(
            bill,
            BillParticipant(billId = billId, displayName = accountName(userId), participantToken = tokenService.newParticipantToken()),
            linkedUserId = userId
        )
        return JoinBillResponse(participant.participantToken, guestSummary(savedBill, participant))
    }

    internal suspend fun accountName(userId: UUID): String = userDirectory.fullName(userId)?.take(MAX_NAME) ?: "Duit user"

    /**
     * Puts the signed-in person's part of a bill into their own expenses. Doing it again changes nothing.
     * Whoever paid gets the whole bill as the expense, and transaction_spending keeps only their part as spending.
     * Anyone else gets just their share, which then follows the split until they edit it.
     */
    // shortcut: a guest who paid for someone else's group still gets only their share; spending is right, "paid out" is low.
    @Transactional
    suspend fun recordShare(userId: UUID, shareToken: String, request: RecordShareRequest): GuestBillSummaryResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val unlocked = billRepository.findByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        val ownsBill = unlocked.ownerUserId == userId
        // Same lock order as creating a split: receipt, then bill.
        val receipt = unlocked.sourceReceiptId?.takeIf { ownsBill }?.let {
            receiptService.lockReceiptForSplit(userId, it).awaitSingleOrNull()
        }
        val bill = billRepository.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val participant = linkedParticipant(bill, request.participantToken, userId)
        val participantId = requireNotNull(participant.id)
        val recorded = participant.expenseId != null || (ownsBill && bill.sourceTransactionId != null)
        if (recorded) return guestSummary(bill, participant)

        val paidByUser = ownsBill && (bill.paidByMemberId == null || bill.paidByMemberId == participant.groupMemberId)
        if (ownsBill && (paidByUser || receipt?.status == "confirmed")) {
            val expense = if (receipt?.status in setOf("pending", "confirmed")) {
                receiptService.confirmForSplit(
                    userId, requireNotNull(receipt), bill.merchantName, bill.totalAmount, bill.currency, bill.createdAt, request.fxRate
                )
            } else {
                transactions.createTransaction(userId, bill.asExpense(bill.totalAmount, "Split bill", request.fxRate))
            }
            val saved = billRepository.save(
                bill.copy(sourceTransactionId = expense.id, sourceTransactionOccurredAt = expense.occurredAt)
            )
            return guestSummary(saved, participant)
        }
        if (participant.totalOwed.signum() == 0) throw BillValidationException("Pick at least one item first")
        val expense = transactions.createTransaction(
            userId, bill.asExpense(participant.totalOwed, "My share of a split bill", request.fxRate)
        )
        billIntegrityRepository.setShareExpense(participantId, expense.id, expense.occurredAt)
        return guestSummary(bill, billParticipantRepository.findById(participantId) ?: throw ParticipantNotFoundException())
    }

    private suspend fun linkedParticipant(bill: Bill, participantToken: String, userId: UUID): BillParticipant {
        val billId = requireNotNull(bill.id)
        val participant = billParticipantRepository.findByParticipantToken(participantToken)
            ?.takeIf { it.billId == billId } ?: throw ParticipantNotFoundException()
        if (participant.linkedUserId == userId) return participant
        if (participant.linkedUserId != null) throw BillValidationException("This person is linked to another Duit account")
        if (billParticipantRepository.findByBillIdAndLinkedUserId(billId, userId) != null) {
            throw BillValidationException("You are already on this bill as someone else")
        }
        val participantId = requireNotNull(participant.id)
        billIntegrityRepository.linkParticipant(participantId, userId)
        return billParticipantRepository.findById(participantId) ?: throw ParticipantNotFoundException()
    }

    private fun Bill.asExpense(amount: BigDecimal, description: String, fxRate: String?) = CreateTransactionRequest(
        amount = amount.toPlainString(),
        currency = currency,
        categoryId = null,
        description = description,
        occurredAt = createdAt,
        fxRate = fxRate,
        merchantName = merchantName
    )

    /** Adds one person to a bill whose row the caller already holds locked, then works every share out again. */
    private suspend fun addParticipant(
        bill: Bill,
        newParticipant: BillParticipant,
        linkedUserId: UUID? = null
    ): Pair<Bill, BillParticipant> {
        val now = billIntegrityRepository.currentTimestamp()
        val currentSnapshot = snapshot(bill)
        prepareLegacyAllocationIfRequired(bill, currentSnapshot)
        val saved = billParticipantRepository.save(newParticipant.copy(joinedAt = now, updatedAt = now))
        linkedUserId?.let { billIntegrityRepository.linkParticipant(requireNotNull(saved.id), it) }
        val participant = saved.copy(linkedUserId = linkedUserId)
        val candidateParticipants = currentSnapshot.participants + participant
        val candidate = calculateCandidate(currentSnapshot.copy(participants = candidateParticipants), currentSnapshot.claims)
        persistAllocationRows(
            participants = candidateParticipants,
            candidateClaims = currentSnapshot.claims,
            allocation = candidate,
            now = now
        )
        val savedBill = billRepository.save(bill.copy(allocationVersion = nextAllocationVersion(bill), updatedAt = now))
        return savedBill to participant
    }

    @Transactional
    suspend fun selectGuestItems(shareToken: String, request: SelectBillItemsRequest): GuestBillSummaryResponse {
        val bill = billRepository.lockByShareToken(shareToken)
            ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val billId = requireNotNull(bill.id)
        val participant = billParticipantRepository.findByParticipantToken(request.participantToken)
            ?: throw ParticipantNotFoundException()
        if (participant.billId != billId) {
            throw ParticipantNotFoundException()
        }

        val currentSnapshot = snapshot(bill)
        val participantId = requireNotNull(participant.id)
        val requestedItemIds = request.itemIds.toSet()
        if (!currentSnapshot.itemsById.keys.containsAll(requestedItemIds)) {
            throw BillValidationException("Selected items must belong to this bill")
        }
        if (!requestedItemIds.containsAll(request.quantities.keys)) {
            throw BillValidationException("A quantity can only be given for a selected item")
        }
        val requestedQuantities = request.quantities.mapValues { (itemId, raw) ->
            try {
                FinancialDecimalPolicy.validateQuantity(raw.trim().toBigDecimal(), "quantities[$itemId]")
            } catch (_: NumberFormatException) {
                throw BillValidationException("Quantity must be a number")
            } catch (error: FinancialValidationException) {
                throw BillValidationException("Quantity is invalid: ${error.reason}")
            }
        }
        val requestedSelection = requestedItemIds.map { it to requestedQuantities[it] }.toSet()
        val currentSelected = currentSnapshot.claims
            .filter { it.participantId == participantId }
            .map { it.billItemId to it.quantity?.setScale(FinancialDecimalPolicy.AMOUNT_SCALE) }
            .toSet()
        if (bill.allocationVersion != request.expectedAllocationVersion) {
            if (currentSelected == requestedSelection) {
                return guestSummary(bill, participant)
            }
            throw StaleBillException()
        }
        if (participant.isPaid && currentSelected != requestedSelection) {
            throw BillPaidAllocationConflictException()
        }
        val legacyPreparation = prepareLegacyAllocationIfRequired(bill, currentSnapshot)

        val candidateClaims = currentSnapshot.claims
            .filterNot { it.participantId == participantId } +
            requestedItemIds.sortedBy { it.toString() }.map { itemId ->
                BillItemClaim(
                    participantId = participantId,
                    billItemId = itemId,
                    billId = billId,
                    quantity = requestedQuantities[itemId]
                )
            }
        val candidate = calculateCandidate(currentSnapshot, candidateClaims)
        validatePaidFreeze(currentSnapshot, candidate, candidateClaims)
        if (currentSelected == requestedSelection && !legacyPreparation.required) {
            return guestSummary(bill, participant)
        }

        billItemClaimRepository.deleteByParticipantId(participantId)
        persistAllocations(
            bill = bill,
            snapshot = currentSnapshot,
            candidateClaims = candidateClaims,
            allocation = candidate,
            targetVersion = nextAllocationVersion(bill)
        )
        val refreshedBill = billRepository.findById(billId) ?: throw GuestBillNotFoundException()
        val refreshedParticipant = billParticipantRepository.findById(participantId) ?: throw ParticipantNotFoundException()
        return guestSummary(refreshedBill, refreshedParticipant)
    }

    /**
     * Adds a group member to a bill whose row the caller already holds locked.
     * Returns the saved bill so a caller adding several members keeps the latest allocation version.
     */
    internal suspend fun addGroupMemberParticipant(bill: Bill, member: SplitGroupMember): Bill {
        val billId = requireNotNull(bill.id)
        val memberId = requireNotNull(member.id)
        if (billParticipantRepository.findByBillIdAndGroupMemberId(billId, memberId) != null) return bill
        return addParticipant(
            bill,
            BillParticipant(
                billId = billId,
                displayName = member.displayName,
                participantToken = tokenService.newParticipantToken(),
                groupMemberId = memberId
            ),
            linkedUserId = member.linkedUserId
        ).first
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
        if (bill.status == "closed") throw BillClosedException()
        if (bill.expiresAt <= Instant.now() || bill.status == "expired") throw BillExpiredException()
        if (bill.status !in setOf("active", "draft")) throw GuestBillNotFoundException()
        return bill
    }

    private suspend fun ensureGuestMutationAllowed(bill: Bill) {
        if (bill.status == "closed") throw BillClosedException()
        val now = billIntegrityRepository.currentTimestamp()
        if (bill.expiresAt <= now || bill.status == "expired") throw BillExpiredException()
        if (bill.status !in setOf("active", "draft")) throw GuestBillNotFoundException()
    }

    private fun ensureOwnerMutationAllowed(bill: Bill) {
        if (bill.status == "closed") throw BillClosedException()
        if (bill.status !in setOf("active", "draft", "expired")) throw BillNotFoundException()
    }

    private fun ensureExpectedVersion(bill: Bill, expectedVersion: Long) {
        if (bill.allocationVersion != expectedVersion) throw StaleBillException()
    }

    private fun nextAllocationVersion(bill: Bill): Long =
        if (bill.allocationVersion == LEGACY_ALLOCATION_VERSION) INITIAL_ALLOCATION_VERSION else bill.allocationVersion + 1

    private fun prepareLegacyAllocationIfRequired(bill: Bill, snapshot: BillSnapshot): LegacyAllocationPreparation {
        if (bill.allocationVersion != LEGACY_ALLOCATION_VERSION) {
            return LegacyAllocationPreparation(required = false, snapshot = snapshot)
        }
        if (snapshot.participants.any { it.isPaid }) {
            throw BillReconciliationRequiredException()
        }
        return LegacyAllocationPreparation(required = true, snapshot = snapshot)
    }

    private suspend fun persistAllocations(
        bill: Bill,
        snapshot: BillSnapshot,
        candidateClaims: List<BillItemClaim>,
        allocation: BillAllocationResult,
        targetVersion: Long
    ): Bill {
        val now = billIntegrityRepository.currentTimestamp()
        persistAllocationRows(
            participants = snapshot.participants,
            candidateClaims = candidateClaims,
            allocation = allocation,
            now = now
        )
        return billRepository.save(
            bill.copy(
                allocationVersion = targetVersion,
                updatedAt = now
            )
        )
    }

    private suspend fun persistAllocationRows(
        participants: List<BillParticipant>,
        candidateClaims: List<BillItemClaim>,
        allocation: BillAllocationResult,
        now: Instant
    ) {
        // Expenses before participants: deleting an expense locks in that order too.
        participants.filter { it.expenseId != null }.forEach { participant ->
            val share = allocation.participants[participant.id]?.totalOwed ?: zeroAmount()
            if (share.compareTo(participant.totalOwed) != 0) billIntegrityRepository.syncShareExpense(participant, share)
        }
        billItemClaimRepository.saveAll(
            candidateClaims.map { claim ->
                claim.copy(
                    allocatedAmount = allocation.claimAllocations[
                        BillAllocationClaimKey(claim.participantId, claim.billItemId)
                    ] ?: zeroAmount()
                )
            }
        ).toList()
        billParticipantRepository.saveAll(
            participants.map { participant ->
                val participantAllocation = allocation.participants[requireNotNull(participant.id)]
                    ?: BillParticipantAllocation(zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount(), zeroAmount())
                participant.copy(
                    subtotalShare = participantAllocation.subtotalShare,
                    taxShare = participantAllocation.taxShare,
                    serviceChargeShare = participantAllocation.serviceChargeShare,
                    totalOwed = participantAllocation.totalOwed,
                    updatedAt = now
                )
            }
        ).toList()
    }

    private fun calculateCandidate(snapshot: BillSnapshot, candidateClaims: List<BillItemClaim>): BillAllocationResult =
        allocationCalculator.calculate(
            BillAllocationInput(
                currency = SupportedCurrency.parse(snapshot.bill.currency),
                subtotal = snapshot.bill.subtotal,
                taxAmount = snapshot.bill.taxAmount,
                serviceCharge = snapshot.bill.serviceCharge,
                totalAmount = snapshot.bill.totalAmount,
                items = snapshot.items.map { BillAllocationItem(requireNotNull(it.id), it.lineTotal, it.quantity) },
                participants = snapshot.participants.map { BillAllocationParticipant(requireNotNull(it.id), it.joinedAt) },
                claims = candidateClaims.map { BillAllocationClaim(it.participantId, it.billItemId, it.quantity) },
                discountAmount = snapshot.bill.discountAmount
            )
        )

    private fun validatePaidFreeze(
        current: BillSnapshot,
        candidate: BillAllocationResult,
        candidateClaims: List<BillItemClaim>
    ) {
        val candidateClaimsByParticipant = candidateClaims.groupBy { it.participantId }
        val currentClaimsByParticipant = current.claims.groupBy { it.participantId }
        current.participants.filter { it.isPaid }.forEach { participant ->
            val participantId = requireNotNull(participant.id)
            val candidateAllocation = candidate.participants[participantId] ?: return@forEach
            val currentClaimKeys = currentClaimsByParticipant[participantId].orEmpty()
                .map { it.billItemId to it.allocatedAmount }
                .sortedBy { it.first.toString() }
            val candidateClaimKeys = candidateClaimsByParticipant[participantId].orEmpty()
                .map {
                    val allocation = candidate.claimAllocations[BillAllocationClaimKey(it.participantId, it.billItemId)] ?: zeroAmount()
                    it.billItemId to allocation
                }
                .sortedBy { it.first.toString() }
            if (currentClaimKeys != candidateClaimKeys ||
                participant.subtotalShare != candidateAllocation.subtotalShare ||
                participant.taxShare != candidateAllocation.taxShare ||
                participant.serviceChargeShare != candidateAllocation.serviceChargeShare ||
                participant.totalOwed != candidateAllocation.totalOwed
            ) {
                if (participant.paidAmount == null || participant.paidAllocationVersion == null || participant.paidAt == null) {
                    throw BillReconciliationRequiredException()
                }
                throw BillPaidAllocationConflictException()
            }
        }
    }

    private suspend fun snapshot(bill: Bill, knownItems: List<BillItem>? = null): BillSnapshot {
        val billId = requireNotNull(bill.id)
        val items = knownItems ?: billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        val participants = billParticipantRepository.findByBillIdOrderByJoinedAtAsc(billId).toList()
        val claims = billItemClaimRepository.findByBillId(billId).toList()
        val allocation = calculateCandidate(
            BillSnapshot(
                bill = bill,
                items = items,
                participants = participants,
                claims = claims,
                allocation = emptyAllocation(),
                itemsById = items.associateBy { requireNotNull(it.id) },
                claimsByParticipant = claims.groupBy { it.participantId }
            ),
            claims
        )
        return BillSnapshot(
            bill = bill,
            items = items,
            participants = participants,
            claims = claims,
            allocation = allocation,
            itemsById = items.associateBy { requireNotNull(it.id) },
            claimsByParticipant = claims.groupBy { it.participantId }
        )
    }

    private fun participantResponses(snapshot: BillSnapshot): List<BillParticipantResponse> =
        snapshot.participants.map { participant -> participant.toResponse(snapshot) }

    private suspend fun guestSummary(bill: Bill, participant: BillParticipant): GuestBillSummaryResponse =
        participant.toGuestSummary(
            snapshot = snapshot(bill),
            qrProfile = bill.paymentQrProfileId?.let { paymentQrProfileRepository.findById(it) }
        )

    private fun validatePayableBasis(currency: SupportedCurrency, financials: DraftBillFinancials) {
        allocationCalculator.calculate(
            BillAllocationInput(
                currency = currency,
                subtotal = financials.subtotal,
                taxAmount = financials.taxAmount,
                serviceCharge = financials.serviceCharge,
                totalAmount = financials.totalAmount,
                items = financials.items.map { BillAllocationItem(UUID.randomUUID(), it.lineTotal) },
                participants = emptyList(),
                claims = emptyList()
            )
        )
    }

    internal fun hashJoinKey(rawKey: String): String {
        if (!JOIN_KEY_PATTERN.matches(rawKey)) throw InvalidIdempotencyKeyException()
        return sha256(rawKey)
    }

    private fun hashJoinRequest(displayName: String): String =
        sha256("bill.join.v1|${displayName.toByteArray(Charsets.UTF_8).size}:$displayName")

    internal fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun emptyAllocation() = BillAllocationResult(
        claimAllocations = emptyMap(),
        participants = emptyMap(),
        itemClaimantCounts = emptyMap(),
        lineAdjustment = zeroAmount(),
        totalAdjustment = zeroAmount(),
        unallocatedSubtotal = zeroAmount(),
        unallocatedTax = zeroAmount(),
        unallocatedServiceCharge = zeroAmount(),
        unallocatedTotal = zeroAmount()
    )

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
        const val INITIAL_ALLOCATION_VERSION: Long = 1
        const val MAX_NAME = 120
        val JOIN_KEY_PATTERN = Regex("^[A-Za-z0-9._:-]{1,128}$")
    }
}

private const val LEGACY_ALLOCATION_VERSION: Long = 0

private data class BillSnapshot(
    val bill: Bill,
    val items: List<BillItem>,
    val participants: List<BillParticipant>,
    val claims: List<BillItemClaim>,
    val allocation: BillAllocationResult,
    val itemsById: Map<UUID, BillItem>,
    val claimsByParticipant: Map<UUID, List<BillItemClaim>>
) {
    val projectsLegacyAllocation: Boolean =
        bill.allocationVersion == LEGACY_ALLOCATION_VERSION && participants.none { it.isPaid }
}

private data class LegacyAllocationPreparation(
    val required: Boolean,
    val snapshot: BillSnapshot
)

private fun zeroAmount(): BigDecimal = BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)

private fun Bill.toOwnerResponse(
    allocation: BillAllocationResult,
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
    discountAmount = discountAmount.toPlainString(),
    allocationVersion = allocationVersion,
    lineAdjustment = allocation.lineAdjustment.toPlainString(),
    totalAdjustment = allocation.totalAdjustment.toPlainString(),
    unallocatedSubtotal = allocation.unallocatedSubtotal.toPlainString(),
    unallocatedTax = allocation.unallocatedTax.toPlainString(),
    unallocatedServiceCharge = allocation.unallocatedServiceCharge.toPlainString(),
    unallocatedTotal = allocation.unallocatedTotal.toPlainString(),
    expiresAt = expiresAt,
    paymentQrProfile = qrProfile?.toResponse(),
    items = items.map { it.toResponse(allocation) },
    participants = participants,
    sourceReceiptId = sourceReceiptId,
    sourceTransactionId = sourceTransactionId
)

private fun Bill.toGuestResponse(
    allocation: BillAllocationResult,
    items: List<BillItem>,
    qrProfile: PaymentQrProfile?
) = GuestBillResponse(
    merchantName = merchantName,
    status = status,
    currency = currency,
    subtotal = subtotal.toPlainString(),
    taxAmount = taxAmount.toPlainString(),
    serviceCharge = serviceCharge.toPlainString(),
    totalAmount = totalAmount.toPlainString(),
    discountAmount = discountAmount.toPlainString(),
    allocationVersion = allocationVersion,
    lineAdjustment = allocation.lineAdjustment.toPlainString(),
    totalAdjustment = allocation.totalAdjustment.toPlainString(),
    unallocatedSubtotal = allocation.unallocatedSubtotal.toPlainString(),
    unallocatedTax = allocation.unallocatedTax.toPlainString(),
    unallocatedServiceCharge = allocation.unallocatedServiceCharge.toPlainString(),
    unallocatedTotal = allocation.unallocatedTotal.toPlainString(),
    expiresAt = expiresAt,
    paymentQrProfile = qrProfile?.toGuestResponse(),
    items = items.map { it.toResponse(allocation) }
)

private fun BillItem.toResponse(allocation: BillAllocationResult) = BillItemResponse(
    id = requireNotNull(id),
    name = name,
    quantity = quantity.toPlainString(),
    unitPrice = unitPrice.toPlainString(),
    lineTotal = lineTotal.toPlainString(),
    claimantCount = allocation.itemClaimantCounts[requireNotNull(id)] ?: 0,
    claimedQuantity = (allocation.itemClaimedQuantities[requireNotNull(id)] ?: zeroAmount()).toPlainString()
)

private fun BillParticipant.toResponse(snapshot: BillSnapshot): BillParticipantResponse {
    val participantId = requireNotNull(id)
    val claims = snapshot.claimsByParticipant[participantId].orEmpty()
    val allocation = snapshot.allocation.participants[participantId]
    val claimAmount = { claim: BillItemClaim ->
        if (snapshot.projectsLegacyAllocation) {
            snapshot.allocation.claimAllocations[BillAllocationClaimKey(claim.participantId, claim.billItemId)] ?: zeroAmount()
        } else {
            claim.allocatedAmount
        }
    }
    val subtotalShareResponse = if (snapshot.projectsLegacyAllocation) allocation?.subtotalShare ?: zeroAmount() else subtotalShare
    val taxShareResponse = if (snapshot.projectsLegacyAllocation) allocation?.taxShare ?: zeroAmount() else taxShare
    val serviceChargeShareResponse = if (snapshot.projectsLegacyAllocation) allocation?.serviceChargeShare ?: zeroAmount() else serviceChargeShare
    val totalOwedResponse = if (snapshot.projectsLegacyAllocation) allocation?.totalOwed ?: zeroAmount() else totalOwed
    val rawItemShare = claims.fold(zeroAmount()) { sum, claim -> sum + claimAmount(claim) }
        .setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
    val lineAdjustmentShare = allocation?.lineAdjustmentShare ?: subtotalShareResponse.subtract(rawItemShare)
        .setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
    val totalAdjustmentShare = allocation?.totalAdjustmentShare
        ?: totalOwedResponse.subtract(subtotalShareResponse).subtract(taxShareResponse).subtract(serviceChargeShareResponse)
            .setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
    return BillParticipantResponse(
        id = participantId,
        displayName = displayName,
        subtotalShare = subtotalShareResponse.toPlainString(),
        taxShare = taxShareResponse.toPlainString(),
        serviceChargeShare = serviceChargeShareResponse.toPlainString(),
        discountShare = (allocation?.discountShare ?: zeroAmount()).toPlainString(),
        totalOwed = totalOwedResponse.toPlainString(),
        lineAdjustmentShare = lineAdjustmentShare.toPlainString(),
        totalAdjustmentShare = totalAdjustmentShare.toPlainString(),
        allocationVersion = snapshot.bill.allocationVersion,
        isPaid = isPaid,
        paidAt = paidAt,
        paidAmount = paidAmount?.toPlainString(),
        paidAllocationVersion = paidAllocationVersion,
        joinedAt = joinedAt,
        updatedAt = updatedAt,
        selectedItems = claims.mapNotNull { claim ->
            val item = snapshot.itemsById[claim.billItemId] ?: return@mapNotNull null
            BillParticipantItemResponse(
                itemId = requireNotNull(item.id),
                itemName = item.name,
                allocatedAmount = claimAmount(claim).toPlainString(),
                quantity = claim.quantity?.toPlainString()
            )
        },
        isOwner = linkedUserId == snapshot.bill.ownerUserId
    )
}

private fun BillParticipant.toGuestSummary(
    snapshot: BillSnapshot,
    qrProfile: PaymentQrProfile?
): GuestBillSummaryResponse {
    val response = toResponse(snapshot)
    val bill = snapshot.bill
    return GuestBillSummaryResponse(
        displayName = displayName,
        currency = bill.currency,
        subtotalShare = response.subtotalShare,
        taxShare = response.taxShare,
        serviceChargeShare = response.serviceChargeShare,
        discountShare = response.discountShare,
        totalOwed = response.totalOwed,
        lineAdjustmentShare = response.lineAdjustmentShare,
        totalAdjustmentShare = response.totalAdjustmentShare,
        allocationVersion = bill.allocationVersion,
        unallocatedSubtotal = snapshot.allocation.unallocatedSubtotal.toPlainString(),
        unallocatedTax = snapshot.allocation.unallocatedTax.toPlainString(),
        unallocatedServiceCharge = snapshot.allocation.unallocatedServiceCharge.toPlainString(),
        unallocatedTotal = snapshot.allocation.unallocatedTotal.toPlainString(),
        isPaid = isPaid,
        paidAt = paidAt,
        paidAmount = paidAmount?.toPlainString(),
        paidAllocationVersion = paidAllocationVersion,
        // An owner doesn't pay themselves back.
        paymentQrProfile = qrProfile?.takeIf { !response.isOwner }?.toGuestResponse(),
        selectedItems = response.selectedItems,
        inExpenses = linkedUserId != null &&
            (expenseId != null || (response.isOwner && bill.sourceTransactionId != null))
    )
}
