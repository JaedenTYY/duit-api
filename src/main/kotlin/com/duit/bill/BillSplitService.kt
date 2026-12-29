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
import java.math.RoundingMode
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
            participants = emptyList(),
            inExpenses = snapshot.inOwnerExpenses
        )
    }

    suspend fun listOwnerBills(ownerUserId: UUID): List<BillSummaryResponse> =
        billIntegrityRepository.ownerHistory(ownerUserId).toList()

    suspend fun getOwnerBill(ownerUserId: UUID, billId: UUID): BillResponse {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId)
            ?: throw BillNotFoundException()
        val snapshot = snapshot(bill)
        val payer = snapshot.payer
        val qrProfile = shownQr(bill, payer)
        return bill.toOwnerResponse(
            allocation = snapshot.allocation,
            items = snapshot.items,
            qrProfile = qrProfile.takeIf { payer == null },
            participants = participantResponses(snapshot),
            inExpenses = snapshot.inOwnerExpenses,
            payer = payer?.let {
                val status = bill.payerQrStatus(it, qrProfile)
                BillPayerResponse(requireNotNull(it.id), it.displayName, status, qrProfile?.toGuestResponse())
            }
        )
    }

    /**
     * The QR to pay with: the owner's own when they paid, the payer's saved one once they agreed to show it, or the
     * one the owner added on this split for a payer who has no account.
     */
    private suspend fun shownQr(bill: Bill, payer: BillParticipant?): PaymentQrProfile? = when {
        payer == null -> bill.paymentQrProfileId?.let { paymentQrProfileRepository.findById(it) }
        payer.linkedUserId != null && payer.linkedUserId == bill.payerQrUserId ->
            paymentQrProfileService.defaultOrSelectedProfile(payer.linkedUserId, null)
        else -> billIntegrityRepository.payerQr(payer)?.let {
            PaymentQrProfile(userId = bill.ownerUserId, provider = "Payment QR", displayName = payer.displayName, qrImageUrl = it)
        }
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
        if (bill.groupId != null) throw BillValidationException("Group bills are settled on the group")
        val participant = billParticipantRepository.findByIdAndBillId(request.participantId, billId)
            ?: throw ParticipantNotFoundException()
        if (bill.wasPaidBy(participant)) throw BillValidationException("This person paid the bill, so there is nothing to pay back")
        if (participant.isPaid == request.isPaid) {
            return participant.toResponse(snapshot(bill))
        }
        val current = snapshot(bill)
        val owed = current.allocation.participants.getValue(request.participantId).totalOwed
        if (request.isPaid) {
            if (owed.signum() <= 0) throw BillValidationException("Participant total owed must be greater than zero before marking paid")
            // The owner confirms the amount on their screen, so it must still be that amount.
            if (request.amount?.toBigDecimal()?.compareTo(owed) != 0) throw StaleBillException()
        }
        val updated = participant.copy(
            isPaid = request.isPaid,
            paidAt = if (request.isPaid) billIntegrityRepository.currentTimestamp() else null,
            paidAmount = owed.takeIf { request.isPaid },
            paidAllocationVersion = nextAllocationVersion(bill).takeIf { request.isPaid }
        )
        val savedBill = reallocate(current, participants = current.participants.map { if (it.id == updated.id) updated else it })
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
        if (bill.paidByParticipantId != null) throw BillValidationException("Someone else paid this bill, so your QR cannot be on it")
        val qrProfile = request.paymentQrProfileId?.let {
            paymentQrProfileRepository.findByIdAndUserId(it, ownerUserId)
                ?: throw PaymentQrProfileNotFoundException()
        }
        if (bill.paymentQrProfileId != qrProfile?.id) reallocate(snapshot(bill), bill.copy(paymentQrProfileId = qrProfile?.id))
        return getOwnerBill(ownerUserId, billId)
    }

    /** Takes [SetBillDiscountRequest.discountAmount] off the whole bill, so the total is what was really paid. */
    @Transactional
    suspend fun setDiscount(ownerUserId: UUID, billId: UUID, request: SetBillDiscountRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val expense = lockSourceExpense(ownerUserId, billId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        val discount = payableAmount(request.discountAmount, bill.currency, "discountAmount")
        if (bill.discountAmount.compareTo(discount) == 0) return getOwnerBill(ownerUserId, billId)
        val total = bill.totalAmount + bill.discountAmount - discount
        if (total.signum() <= 0) throw BillValidationException("The discount must be less than the bill total")
        val current = snapshot(bill)
        // A discount is for everyone, so it cannot be added around people who already paid.
        if (current.paid.isNotEmpty()) throw BillPaidAllocationConflictException()
        reallocate(current, bill.copy(totalAmount = total, discountAmount = discount))
        moveSourceExpense(expense, bill, total)
        return getOwnerBill(ownerUserId, billId)
    }

    /**
     * Locks the expense a bill was recorded as, if any. Call it before locking the bill:
     * every split takes its locks in the order receipt, expense, bill.
     */
    private suspend fun lockSourceExpense(ownerUserId: UUID, billId: UUID): Transaction? {
        val bill = billRepository.findByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        val receiptExpenseId = bill.sourceReceiptId?.let {
            receiptService.lockReceiptForSplit(ownerUserId, it).awaitSingleOrNull()?.transactionId
        }
        return (bill.sourceTransactionId ?: receiptExpenseId)?.let {
            transactions.lockForBillSplit(ownerUserId, it).awaitSingleOrNull()
        }
    }

    /** The recorded expense is the whole bill, so it follows a new total unless its owner already changed it. */
    private suspend fun moveSourceExpense(expense: Transaction?, before: Bill, total: BigDecimal) {
        if (expense == null || expense.currency != before.currency || expense.amount.compareTo(before.totalAmount) != 0) return
        if (expense.amount.compareTo(total) == 0) return
        transactions.updateTransaction(
            before.ownerUserId,
            requireNotNull(expense.id),
            UpdateTransactionRequest(expectedVersion = expense.version, amount = total.toPlainString())
        )
    }

    private fun payableAmount(raw: String, currency: String, field: String): BigDecimal {
        val amount = FinancialDecimalPolicy.validateNonNegativeAmount(raw.toBigDecimal(), field)
        if (amount.stripTrailingZeros().scale() > SupportedCurrency.parse(currency).displayScale) {
            throw BillValidationException("$field has too many decimal places for $currency")
        }
        return amount
    }

    /** Saves the owner's edits to a bill's lines in one go: names, prices, how many shares, and who had them. */
    @Transactional
    suspend fun updateItems(ownerUserId: UUID, billId: UUID, request: UpdateBillItemsRequest): BillResponse =
        editItems(ownerUserId, billId) { current ->
            val edits = request.items.associateBy { it.itemId }
            if (edits.size != request.items.size || !current.itemsById.keys.containsAll(edits.keys)) {
                throw BillValidationException("Each edited item must be on this bill, once")
            }
            val people = current.participants.map { requireNotNull(it.id) }.toSet()
            if (!people.containsAll(edits.values.flatMap { it.shares.orEmpty().keys })) {
                throw BillValidationException("Shares can only go to people on this bill")
            }
            var claims = current.claims
            val items = current.items.map { item ->
                val edit = edits[item.id] ?: return@map item
                val edited = item.edited(edit, current.bill.currency)
                if (edit.shares == null && edit.shareCount == null) return@map edited
                val given = edit.shares.orEmpty()
                val line = if (edit.shareCount == null) edited.splitFor(given, current) else edited
                claims = line.share(given, claims)
                line
            }
            items to claims
        }

    @Transactional
    suspend fun addItem(ownerUserId: UUID, billId: UUID, request: AddBillItemRequest): BillResponse =
        editItems(ownerUserId, billId) { current ->
            val price = payableAmount(request.lineTotal, current.bill.currency, "lineTotal")
            val item = BillItem(
                billId = billId, name = request.name.trim(), quantity = BigDecimal.ONE, unitPrice = price, lineTotal = price
            )
            current.items + item to current.claims
        }

    @Transactional
    suspend fun removeItem(ownerUserId: UUID, billId: UUID, itemId: UUID): BillResponse =
        editItems(ownerUserId, billId) { current ->
            if (itemId !in current.itemsById) throw BillValidationException("This item is not on this bill")
            if (current.items.size == 1) throw BillValidationException("A split needs at least one item")
            current.items.filterNot { it.id == itemId } to current.claims.filterNot { it.billItemId == itemId }
        }

    /** Every change to a bill's lines: works the total and everyone's share out again, and moves the recorded expense. */
    private suspend fun editItems(
        ownerUserId: UUID,
        billId: UUID,
        edit: (BillSnapshot) -> Pair<List<BillItem>, List<BillItemClaim>>
    ): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val expense = lockSourceExpense(ownerUserId, billId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        val current = snapshot(bill)
        val (edited, claims) = edit(current)
        // A new line needs its ID before it can be shared out.
        val items = edited.map { if (it == current.itemsById[it.id]) it else billItemRepository.save(it) }
        val priceChange = items.sumOf { it.lineTotal } - current.items.sumOf { it.lineTotal }
        val nextBill = if (priceChange.signum() == 0) bill else bill.repriced(current.allocation, priceChange)
        val totalFollows = nextBill.totalAmount.compareTo(bill.totalAmount + priceChange) == 0
        ensurePaidPeopleKeepTheirs(current, items, claims, totalFollows)
        reallocate(current, nextBill, items, claims = claims)
        billItemRepository.deleteAll(current.items.filter { old -> items.none { it.id == old.id } })
        moveSourceExpense(expense, bill, nextBill.totalAmount)
        return getOwnerBill(ownerUserId, billId)
    }

    /**
     * Someone marked as paid keeps the amount they paid, so other people's items can still change around them. Their own
     * items cannot, and neither can a total that no longer follows its lines, because that is spread over everyone.
     */
    private fun ensurePaidPeopleKeepTheirs(
        current: BillSnapshot,
        items: List<BillItem>,
        claims: List<BillItemClaim>,
        totalFollows: Boolean
    ) {
        if (current.paid.isEmpty()) return
        fun picks(from: List<BillItemClaim>) =
            from.filter { it.participantId in current.paid }.map { Triple(it.participantId, it.billItemId, it.quantity) }.toSet()
        val next = items.associateBy { it.id }
        val theirLines = picks(current.claims).map { (_, itemId, _) -> itemId }.toSet()
        val sameLines = theirLines.all { itemId ->
            val line = current.itemsById.getValue(itemId)
            next[itemId]?.let { it.lineTotal.compareTo(line.lineTotal) == 0 && it.shareCount == line.shareCount } == true
        }
        // Nothing is left on a line they paid for in full, so nobody can be added to it either.
        val joinsPaidLine = claims.any { it.id == null && it.billItemId in theirLines && it.billItemId in current.allocation.takenItems }
        if (!totalFollows || !sameLines || joinsPaidLine || picks(current.claims) != picks(claims)) {
            throw BillPaidAllocationConflictException()
        }
    }

    /**
     * Gives people their shares of this line, 0 to take them off. Anyone not named keeps theirs. On a line that is counted
     * in shares everyone has a number of them; a single dish is shared equally by whoever has it, until someone gets two.
     */
    private fun BillItem.share(given: Map<UUID, Int>, claims: List<BillItemClaim>): List<BillItemClaim> {
        if (given.values.any { it !in 0..MAX_SHARES }) throw BillValidationException("Shares must be between 0 and $MAX_SHARES")
        val counted = shares != null || given.values.any { it > 1 }
        val (onLine, elsewhere) = claims.partition { it.billItemId == id }
        val newcomers = (given.keys - onLine.map { it.participantId }.toSet())
            .map { BillItemClaim(participantId = it, billItemId = requireNotNull(id), billId = billId) }
        return elsewhere + (onLine + newcomers).filterNot { given[it.participantId] == 0 }.map { claim ->
            val number = given[claim.participantId]?.toBigDecimal()?.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            claim.copy(quantity = if (counted) number ?: claim.quantity ?: ONE_SHARE else null)
        }
    }

    /**
     * The owner can always add one more person: a line that is full is then split into one more share. Taking that person
     * off again undoes it, unless someone already paid for their part of it.
     */
    private fun BillItem.splitFor(given: Map<UUID, Int>, current: BillSnapshot): BillItem {
        val had = current.claims.filter { it.billItemId == id }.associate { it.participantId to (it.quantity ?: ONE_SHARE) }
        val wanted = (had + given.mapValues { it.value.toBigDecimal() }).values.sumOf { it }
        val ways = shares
        val next = when {
            ways == null -> if (given.values.any { it > 1 }) wanted else return this
            wanted > ways -> wanted
            ways > ownShares && had.values.sumOf { it } >= ways && had.keys.none { it in current.paid } -> wanted.max(ownShares)
            else -> return this
        }
        return split(next.setScale(0, RoundingMode.CEILING).intValueExact())
    }

    private fun BillItem.split(ways: Int): BillItem {
        if (ways > MAX_SHARES) throw BillValidationException("An item can have up to $MAX_SHARES shares")
        // Its own number needs no count: one share of a single dish is just the dish, which people can still share equally.
        return copy(shareCount = ways.takeUnless { it.toBigDecimal().compareTo(ownShares) == 0 })
    }

    private fun BillItem.edited(edit: UpdateBillItemRequest, currency: String): BillItem {
        val price = edit.lineTotal?.let { payableAmount(it, currency, "lineTotal") }?.takeIf { it.compareTo(lineTotal) != 0 }
        return copy(
            name = edit.name?.trim()?.ifBlank { throw BillValidationException("An item needs a name") } ?: name,
            lineTotal = price ?: lineTotal,
            unitPrice = price?.let {
                val unit = it.divide(quantity, FinancialDecimalPolicy.AMOUNT_SCALE, FinancialDecimalPolicy.ROUNDING_MODE)
                FinancialDecimalPolicy.validateNonNegativeAmount(unit, "unitPrice")
            } ?: unitPrice
        ).let { line -> edit.shareCount?.let { line.split(it) } ?: line }
    }

    /**
     * A new price moves the subtotal and total with it. The exception is a bill whose lines did not add up to what was
     * printed: there the edit is fixing a misread line, so the printed amounts stay.
     */
    private fun Bill.repriced(before: BillAllocationResult, priceChange: BigDecimal): Bill {
        // Cash bills are rounded to the nearest 5 sen, which is not a misread line.
        val rounding = BigDecimal(5).movePointLeft(SupportedCurrency.parse(currency).displayScale)
        val linesAddUp = before.lineAdjustment.abs() <= rounding
        val totalAddsUp = linesAddUp && before.totalAdjustment.abs() <= rounding
        return copy(
            subtotal = if (linesAddUp) subtotal + priceChange else subtotal,
            totalAmount = if (totalAddsUp) totalAmount + priceChange else totalAmount
        )
    }

    /** Adds someone who has no phone with them. The owner picks for them, so their access token is never handed out. */
    @Transactional
    suspend fun addNamedParticipant(ownerUserId: UUID, billId: UUID, request: AddBillParticipantRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        if (bill.groupId != null) throw BillValidationException("Add people to the group, not to one of its bills")
        addParticipant(
            bill,
            BillParticipant(
                billId = billId,
                displayName = personName(request.displayName),
                participantToken = tokenService.newParticipantToken()
            )
        )
        return getOwnerBill(ownerUserId, billId)
    }

    internal fun personName(raw: String): String = raw.trim().also {
        if (it.isEmpty() || it.length > MAX_NAME) throw BillValidationException("A name must be 1 to $MAX_NAME characters")
    }

    /** Takes off someone the owner added by name. What they had is free to pick again. */
    @Transactional
    suspend fun removeNamedParticipant(ownerUserId: UUID, billId: UUID, participantId: UUID): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        val participant = billParticipantRepository.findByIdAndBillId(participantId, billId) ?: throw ParticipantNotFoundException()
        if (!participant.isRemovableFrom(bill)) throw BillValidationException("Only someone you added, who did not pay, can be removed")
        dropParticipant(bill, participant)
        return getOwnerBill(ownerUserId, billId)
    }

    /** Takes one person off a bill whose row the caller already holds locked, then works every share out again. */
    internal suspend fun dropParticipant(bill: Bill, participant: BillParticipant) {
        if (participant.isPaid) throw BillPaidAllocationConflictException()
        val current = snapshot(bill)
        billParticipantRepository.delete(participant)
        reallocate(
            current,
            participants = current.participants.filterNot { it.id == participant.id },
            claims = current.claims.filterNot { it.participantId == participant.id }
        )
    }

    /** Says who paid the whole bill. Everyone else then owes that person instead of the bill's owner. */
    @Transactional
    suspend fun setPayer(ownerUserId: UUID, billId: UUID, request: SetBillPayerRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureOwnerMutationAllowed(bill)
        if (bill.groupId != null) throw BillValidationException("Set who paid a group's bill on the group")
        val people = billParticipantRepository.findByBillIdOrderByJoinedAtAsc(billId).toList()
        val chosen = request.participantId?.let { id -> people.firstOrNull { it.id == id } ?: throw ParticipantNotFoundException() }
        // Choosing the owner's own row is the same as choosing nobody else.
        val payerId = chosen?.takeIf { it.linkedUserId != ownerUserId }?.id
        if (payerId == bill.paidByParticipantId) return getOwnerBill(ownerUserId, billId)
        // "Paid" means paid back to the old payer, so it cannot carry over.
        if (people.any { it.isPaid }) throw BillPaidAllocationConflictException()
        // Who paid is not part of anyone's share, so friends who are picking right now are not interrupted by a new version.
        billRepository.save(
            bill.copy(
                paidByParticipantId = payerId,
                paymentQrProfileId = if (payerId == null) paymentQrProfileService.defaultOrSelectedProfile(ownerUserId, null)?.id else null,
                payerQrUserId = null,
                payerQrDeclined = false,
                updatedAt = billIntegrityRepository.currentTimestamp()
            )
        )
        billIntegrityRepository.removePayerQr(billId)
        return getOwnerBill(ownerUserId, billId)
    }

    /** The QR to pay a friend who has no account, for this split only. It goes away with the guest link. */
    @Transactional
    suspend fun setPayerQr(ownerUserId: UUID, billId: UUID, request: SetPayerQrRequest): BillResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val payer = bill.paidByParticipantId?.let { billParticipantRepository.findByIdAndBillId(it, billId) }
        // Someone with an account answers for themselves, in answerPayerQr.
        if (payer == null || payer.linkedUserId != null) {
            throw BillValidationException("A QR can only be added for someone who paid and has no Duit account")
        }
        billIntegrityRepository.removePayerQr(billId)
        request.qrImageUrl?.let { billIntegrityRepository.addPayerQr(billId, requireNotNull(payer.id), it) }
        return getOwnerBill(ownerUserId, billId)
    }

    /** Run hourly: a QR added for one split does not outlive its guest link. */
    suspend fun removeEndedPayerQrs() = billIntegrityRepository.removeEndedPayerQrs()

    /** The payer's own answer to showing their saved QR on this bill. Until they say yes, nobody sees it. */
    @Transactional
    suspend fun answerPayerQr(userId: UUID, shareToken: String, request: PayerQrRequest): GuestBillSummaryResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val bill = billRepository.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val participant = linkedParticipant(bill, request.participantToken, userId)
        if (participant.id != bill.paidByParticipantId) throw BillValidationException("Only the person who paid can show a QR here")
        if (request.show && paymentQrProfileService.defaultOrSelectedProfile(userId, null) == null) {
            throw PaymentQrProfileNotFoundException()
        }
        val saved = billRepository.save(
            bill.copy(
                payerQrUserId = userId.takeIf { request.show },
                payerQrDeclined = !request.show,
                updatedAt = billIntegrityRepository.currentTimestamp()
            )
        )
        // Their own answer replaces a QR the owner added before they had an account.
        billIntegrityRepository.removePayerQr(requireNotNull(bill.id))
        return guestSummary(saved, participant)
    }

    suspend fun getGuestBill(shareToken: String): GuestBillResponse {
        val bill = activeGuestBill(shareToken)
        val snapshot = snapshot(bill)
        // The owner's QR only. A payer agreed to show theirs to people on the bill, so it is in their summary instead.
        val qrProfile = shownQr(bill, payer = null)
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
        ensureSignedInMutationAllowed(bill, userId)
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
    // shortcut: a guest who paid someone else's bill still gets only their share; spending is right, "paid out" is low.
    @Transactional
    suspend fun recordShare(userId: UUID, shareToken: String, request: RecordShareRequest): GuestBillSummaryResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val unlocked = billRepository.findByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        ensureSignedInMutationAllowed(unlocked, userId)
        val (bill, participant) = recordOwnShare(userId, unlocked, request.participantToken, request.fxRate)
        return guestSummary(bill, participant)
    }

    /** [recordShare] without the check that the split is still open: a share can go into expenses after its group closes. */
    internal suspend fun recordOwnShare(
        userId: UUID,
        unlocked: Bill,
        participantToken: String,
        fxRate: String?
    ): Pair<Bill, BillParticipant> {
        val ownsBill = unlocked.ownerUserId == userId
        // Same lock order as creating a split: receipt, then bill.
        val receipt = unlocked.sourceReceiptId?.takeIf { ownsBill }?.let {
            receiptService.lockReceiptForSplit(userId, it).awaitSingleOrNull()
        }
        val bill = billRepository.lockByShareToken(unlocked.shareToken) ?: throw GuestBillNotFoundException()
        val participant = linkedParticipant(bill, participantToken, userId)
        val participantId = requireNotNull(participant.id)
        val recorded = participant.expenseId != null || (ownsBill && bill.sourceTransactionId != null)
        if (recorded) return bill to participant

        val paidByUser = ownsBill && bill.wasPaidBy(participant)
        if (ownsBill && (paidByUser || receipt?.status == "confirmed")) {
            val expense = if (receipt?.status in setOf("pending", "confirmed")) {
                receiptService.confirmForSplit(
                    userId, requireNotNull(receipt), bill.merchantName, bill.totalAmount, bill.currency, bill.createdAt, fxRate
                )
            } else {
                transactions.createTransaction(userId, bill.asExpense(bill.totalAmount, "Split bill", fxRate))
            }
            val saved = billRepository.save(
                bill.copy(sourceTransactionId = expense.id, sourceTransactionOccurredAt = expense.occurredAt)
            )
            return saved to participant
        }
        if (participant.totalOwed.signum() == 0) throw BillValidationException("Pick at least one item first")
        val expense = transactions.createTransaction(
            userId, bill.asExpense(participant.totalOwed, "My share of a split bill", fxRate)
        )
        billIntegrityRepository.setShareExpense(participantId, expense.id, expense.occurredAt)
        return bill to (billParticipantRepository.findById(participantId) ?: throw ParticipantNotFoundException())
    }

    private suspend fun linkedParticipant(bill: Bill, participantToken: String, userId: UUID): BillParticipant {
        val billId = requireNotNull(bill.id)
        val participant = participantOn(bill, participantToken)
        if (participant.linkedUserId == userId) return participant
        if (participant.linkedUserId != null) throw BillValidationException("This person is linked to another Duit account")
        if (billParticipantRepository.findByBillIdAndLinkedUserId(billId, userId) != null) {
            throw BillValidationException("You are already on this bill as someone else")
        }
        // Someone who opened their own link as a guest, then named that guest the payer: linking would leave the bill
        // saying someone else paid. They choose themselves as the payer first.
        if (userId == bill.ownerUserId && participant.id == bill.paidByParticipantId) {
            throw BillValidationException("Mark yourself as the payer on your own split first")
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
        val current = snapshot(bill)
        if (current.participants.size >= MAX_PEOPLE) throw BillValidationException("A split can have up to $MAX_PEOPLE people")
        val saved = billParticipantRepository.save(newParticipant.copy(joinedAt = now, updatedAt = now))
        linkedUserId?.let { billIntegrityRepository.linkParticipant(requireNotNull(saved.id), it) }
        val participant = saved.copy(linkedUserId = linkedUserId)
        return reallocate(current, participants = current.participants + participant) to participant
    }

    /**
     * One tap: how many shares of one item this person has now, and if they say so how many ways it is split. It names only that person and that item, so people
     * tapping at the same time queue for the bill's row for a moment and are never refused for having an old page.
     */
    @Transactional
    suspend fun pickItem(shareToken: String, request: PickBillItemRequest): GuestPicksResponse {
        val bill = billRepository.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        ensureGuestMutationAllowed(bill)
        val participant = participantOn(bill, request.participantToken)
        val participantId = requireNotNull(participant.id)
        val current = snapshot(bill)
        val saved = current.itemsById[request.itemId] ?: throw BillValidationException("This item is not on this bill")
        if (request.shareCount != null && request.shares == 0) throw BillValidationException("Only someone who has an item can split it")
        val item = request.shareCount?.let { saved.split(it) } ?: saved
        if (request.shares > 1 && item.shares == null) throw BillValidationException("A single dish is shared equally")
        val hasIt = current.claims.any { it.participantId == participantId && it.billItemId == item.id }
        if (request.shares > 0 && !hasIt && item.id in current.allocation.takenItems) throw BillItemOverClaimedException()
        val claims = item.share(mapOf(participantId to request.shares), current.claims)
        val changed = item != saved || claims.toSet() != current.claims.toSet()
        if (changed && participant.isPaid) throw BillPaidAllocationConflictException()
        if (!changed) return guestPicks(bill, participantId)
        val items = current.items.map { if (it.id == item.id) item else it }
        if (item != saved) {
            // Going back to one share would otherwise take away the shares friends already have.
            val held = claims.filter { it.billItemId == item.id }.sumOf { it.quantity ?: ONE_SHARE }
            if (held > requireNotNull(request.shareCount).toBigDecimal()) throw BillItemOverClaimedException()
            ensurePaidPeopleKeepTheirs(current, items, claims, totalFollows = true)
            billItemRepository.save(item)
        }
        return guestPicks(reallocate(current, items = items, claims = claims), participantId)
    }

    /** What a guest's open page needs after someone else taps, without the QR pictures. */
    suspend fun getGuestPicks(shareToken: String, participantToken: String): GuestPicksResponse {
        val bill = activeGuestBill(shareToken)
        return guestPicks(bill, requireNotNull(participantOn(bill, participantToken).id))
    }

    private suspend fun guestPicks(bill: Bill, participantId: UUID): GuestPicksResponse {
        val snapshot = snapshot(bill)
        val me = snapshot.participants.single { it.id == participantId }
        val mine = me.toResponse(snapshot)
        return GuestPicksResponse(
            bill = bill.toGuestResponse(snapshot.allocation, snapshot.items, qrProfile = null),
            selectedItems = mine.selectedItems,
            totalOwed = mine.totalOwed,
            isPaid = mine.isPaid,
            inExpenses = me.inExpenses(bill)
        )
    }

    private suspend fun participantOn(bill: Bill, participantToken: String): BillParticipant =
        billParticipantRepository.findByParticipantToken(participantToken)?.takeIf { it.billId == bill.id }
            ?: throw ParticipantNotFoundException()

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
        return guestSummary(bill, participantOn(bill, participantToken))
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

    /** The link's expiry date stops friends. Owners can still take their own share of their own bill. */
    private suspend fun ensureSignedInMutationAllowed(bill: Bill, userId: UUID) =
        if (bill.ownerUserId == userId) ensureOwnerMutationAllowed(bill) else ensureGuestMutationAllowed(bill)

    private fun ensureOwnerMutationAllowed(bill: Bill) {
        if (bill.status == "closed") throw BillClosedException()
        if (bill.status !in setOf("active", "draft", "expired")) throw BillNotFoundException()
    }

    private fun nextAllocationVersion(bill: Bill): Long =
        if (bill.allocationVersion == LEGACY_ALLOCATION_VERSION) INITIAL_ALLOCATION_VERSION else bill.allocationVersion + 1

    /**
     * Works everyone's share out again and saves the rows that changed, so a tap stays quick with many people on the bill.
     * The caller holds the bill's row lock. The version only tells open pages which copy of the bill is newer.
     */
    private suspend fun reallocate(
        current: BillSnapshot,
        bill: Bill = current.bill,
        items: List<BillItem> = current.items,
        participants: List<BillParticipant> = current.participants,
        claims: List<BillItemClaim> = current.claims
    ): Bill {
        if (bill.allocationVersion == LEGACY_ALLOCATION_VERSION && current.paid.isNotEmpty()) {
            throw BillReconciliationRequiredException()
        }
        val allocation = calculateCandidate(bill, items, participants, claims)
        val now = billIntegrityRepository.currentTimestamp()
        // Expenses before participants: deleting an expense locks in that order too.
        participants.filter { it.expenseId != null }.forEach { participant ->
            val share = allocation.participants.getValue(requireNotNull(participant.id)).totalOwed
            if (share.compareTo(participant.totalOwed) != 0) billIntegrityRepository.syncShareExpense(participant, share)
        }
        val kept = claims.mapNotNull { it.id }.toSet()
        billItemClaimRepository.deleteAll(current.claims.filterNot { it.id in kept })
        val claimsBefore = current.claims.toSet()
        billItemClaimRepository.saveAll(
            claims.map {
                it.copy(allocatedAmount = allocation.claimAllocations.getValue(BillAllocationClaimKey(it.participantId, it.billItemId)))
            }.filterNot { it in claimsBefore }
        ).toList()
        val peopleBefore = current.participants.toSet()
        billParticipantRepository.saveAll(
            participants.map {
                val share = allocation.participants.getValue(requireNotNull(it.id))
                it.copy(
                    subtotalShare = share.subtotalShare,
                    taxShare = share.taxShare,
                    serviceChargeShare = share.serviceChargeShare,
                    totalOwed = share.totalOwed,
                    rounding = share.rounding
                )
            }.filterNot { it in peopleBefore }.map { it.copy(updatedAt = now) }
        ).toList()
        return billRepository.save(bill.copy(allocationVersion = nextAllocationVersion(bill), updatedAt = now))
    }

    private fun calculateCandidate(
        bill: Bill,
        items: List<BillItem>,
        participants: List<BillParticipant>,
        claims: List<BillItemClaim>
    ): BillAllocationResult {
        // Before allocation versions existed, paid rows were not kept reliably, so those bills are worked out afresh.
        val paid = participants.filter { it.isPaid && bill.allocationVersion != LEGACY_ALLOCATION_VERSION }.map { it.id }.toSet()
        return allocationCalculator.calculate(
            BillAllocationInput(
                currency = SupportedCurrency.parse(bill.currency),
                subtotal = bill.subtotal,
                taxAmount = bill.taxAmount,
                serviceCharge = bill.serviceCharge,
                totalAmount = bill.totalAmount,
                items = items.map {
                    BillAllocationItem(requireNotNull(it.id), it.lineTotal, it.shareCount?.toBigDecimal() ?: it.quantity)
                },
                participants = participants.map {
                    val settled = BillSettledShare(it.subtotalShare, it.taxShare, it.serviceChargeShare, it.totalOwed, it.rounding)
                    BillAllocationParticipant(requireNotNull(it.id), it.joinedAt, settled.takeIf { _ -> it.id in paid })
                },
                claims = claims.map {
                    BillAllocationClaim(it.participantId, it.billItemId, it.quantity, it.allocatedAmount.takeIf { _ -> it.participantId in paid })
                },
                discountAmount = bill.discountAmount
            )
        )
    }

    private suspend fun snapshot(bill: Bill, knownItems: List<BillItem>? = null): BillSnapshot {
        val billId = requireNotNull(bill.id)
        val items = knownItems ?: billItemRepository.findByBillIdOrderByCreatedAtAsc(billId).toList()
        val participants = billParticipantRepository.findByBillIdOrderByJoinedAtAsc(billId).toList()
        val claims = billItemClaimRepository.findByBillId(billId).toList()
        val allocation = calculateCandidate(bill, items, participants, claims)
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

    private suspend fun guestSummary(bill: Bill, participant: BillParticipant): GuestBillSummaryResponse {
        val snapshot = snapshot(bill)
        return participant.toGuestSummary(
            snapshot = snapshot,
            qrProfile = shownQr(bill, snapshot.payer),
            fxRate = bill.groupId?.let { billIntegrityRepository.groupFxRate(it) }
        )
    }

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
        const val MAX_SHARES = 100
        // Every tap works out everyone's share, so a link passed around cannot grow a bill without end.
        const val MAX_PEOPLE = 100
        val ONE_SHARE: BigDecimal = BigDecimal("1.0000")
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
    val paid: Set<UUID?> = participants.filter { it.isPaid }.map { it.id }.toSet()

    val projectsLegacyAllocation: Boolean = bill.allocationVersion == LEGACY_ALLOCATION_VERSION && paid.isEmpty()

    /** Who paid, when it was not the bill's owner. */
    val payer: BillParticipant? = bill.paidByParticipantId?.let { id -> participants.firstOrNull { it.id == id } }

    /** The owner's part is in their own expenses: as the whole bill when they paid, as just their share when they did not. */
    val inOwnerExpenses: Boolean =
        bill.sourceTransactionId != null || participants.any { it.linkedUserId == bill.ownerUserId && it.expenseId != null }
}

private fun zeroAmount(): BigDecimal = BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)

private fun Bill.wasPaidBy(participant: BillParticipant): Boolean = when {
    paidByMemberId != null -> participant.groupMemberId == paidByMemberId
    paidByParticipantId != null -> participant.id == paidByParticipantId
    else -> participant.linkedUserId == ownerUserId
}

private fun Bill.payerQrStatus(payer: BillParticipant, shownQr: PaymentQrProfile?): PayerQrStatus = when {
    shownQr != null -> PayerQrStatus.shown
    payer.linkedUserId == null -> PayerQrStatus.no_account
    payerQrDeclined -> PayerQrStatus.declined
    else -> PayerQrStatus.waiting
}

/** Someone the owner added by name: they never joined on their own phone or account, and are not a group's member. */
private fun BillParticipant.isRemovableFrom(bill: Bill): Boolean =
    joinKeyHash == null && linkedUserId == null && groupMemberId == null && id != bill.paidByParticipantId

/** How many shares this line is counted in. Null: a single dish, shared equally by whoever picks it. */
private val BillItem.shares: BigDecimal?
    get() = shareCount?.toBigDecimal() ?: ownShares.takeIf { it > BigDecimal.ONE }

/** What the receipt says: "3 Teh Ais" is three shares. Anything weighed or bought once is one. */
private val BillItem.ownShares: BigDecimal
    get() = quantity.takeIf { it.stripTrailingZeros().scale() <= 0 } ?: BigDecimal.ONE

internal fun BillParticipant.inExpenses(bill: Bill): Boolean =
    linkedUserId != null && (expenseId != null || (linkedUserId == bill.ownerUserId && bill.sourceTransactionId != null))

private fun Bill.toOwnerResponse(
    allocation: BillAllocationResult,
    items: List<BillItem>,
    qrProfile: PaymentQrProfile?,
    participants: List<BillParticipantResponse>,
    inExpenses: Boolean,
    payer: BillPayerResponse? = null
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
    sourceTransactionId = sourceTransactionId,
    groupId = groupId,
    payer = payer,
    inExpenses = inExpenses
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
    claimedQuantity = (allocation.itemClaimedQuantities[requireNotNull(id)] ?: zeroAmount()).toPlainString(),
    shareCount = shareCount,
    taken = id in allocation.takenItems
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
        // In the receipt's order.
        selectedItems = snapshot.items.mapNotNull { item ->
            val claim = claims.firstOrNull { it.billItemId == item.id } ?: return@mapNotNull null
            BillParticipantItemResponse(
                itemId = requireNotNull(item.id),
                itemName = item.name,
                allocatedAmount = claimAmount(claim).toPlainString(),
                quantity = claim.quantity?.toPlainString()
            )
        },
        isOwner = linkedUserId == snapshot.bill.ownerUserId,
        onDuit = linkedUserId != null,
        removable = isRemovableFrom(snapshot.bill)
    )
}

private fun BillParticipant.toGuestSummary(
    snapshot: BillSnapshot,
    qrProfile: PaymentQrProfile?,
    fxRate: BigDecimal?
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
        // Nobody pays themselves back.
        paymentQrProfile = qrProfile?.takeIf { !bill.wasPaidBy(this) }?.toGuestResponse(),
        selectedItems = response.selectedItems,
        inExpenses = inExpenses(bill),
        payer = snapshot.payer?.let { payer ->
            if (payer.id != id) return@let GuestBillPayerResponse(payer.displayName, isYou = false)
            GuestBillPayerResponse(
                displayName = displayName,
                isYou = true,
                qrStatus = bill.payerQrStatus(payer, qrProfile),
                owedBy = snapshot.participants.filterNot { it.id == id }.map {
                    GuestBillOwedResponse(it.displayName, it.toResponse(snapshot).totalOwed, it.isPaid)
                }
            )
        },
        fxRate = fxRate?.toPlainString()
    )
}
