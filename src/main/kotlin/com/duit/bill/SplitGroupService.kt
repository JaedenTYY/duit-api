package com.duit.bill

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.SupportedCurrency
import com.duit.privacy.DeletionGuard
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Group tabs: many bills, one settle-up. Each bill keeps its own claims and allocation version;
 * the group only adds who paid each bill and which participant row belongs to which member.
 * Lock order is always group row, then bill row, so group and bill mutations cannot deadlock.
 */
@Service
class SplitGroupService(
    private val groups: SplitGroupRepository,
    private val members: SplitGroupMemberRepository,
    private val groupBills: SplitGroupBillRepository,
    private val billRepository: BillRepository,
    private val billParticipantRepository: BillParticipantRepository,
    private val billSplitService: BillSplitService,
    private val tokenService: BillTokenService,
    private val deletionGuard: DeletionGuard
) {
    @Transactional
    suspend fun create(ownerUserId: UUID, request: CreateSplitGroupRequest): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val name = request.name.trim().ifBlank { throw BillValidationException("Group name must not be blank") }
        val ownerName = request.ownerDisplayName?.trim()?.takeIf { it.isNotBlank() } ?: "Owner"
        val currency = SupportedCurrency.parse(request.currency ?: SupportedCurrency.MYR.name)
        val group = groups.save(
            SplitGroup(
                ownerUserId = ownerUserId,
                name = name,
                shareToken = tokenService.newShareToken(),
                currency = currency.name,
                fxRate = groupRate(currency, request.fxRate)
            )
        )
        members.save(
            SplitGroupMember(
                groupId = requireNotNull(group.id),
                displayName = ownerName.take(120),
                memberToken = tokenService.newParticipantToken(),
                linkedUserId = ownerUserId
            )
        )
        request.memberNames.forEach { addNamed(group, it) }
        return view(group, viewerUserId = ownerUserId)
    }

    /** Changes the currency and exchange rate. Receipts fix the currency, because their amounts are already in it. */
    @Transactional
    suspend fun update(ownerUserId: UUID, groupId: UUID, request: UpdateSplitGroupRequest): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        if (group.status != "open") throw BillClosedException()
        val currency = SupportedCurrency.parse(request.currency)
        if (currency.name != group.currency && groupBills.findByGroupIdOrderByCreatedAtAsc(groupId).toList().isNotEmpty()) {
            throw BillValidationException("The currency is fixed once a group has receipts")
        }
        val saved = groups.save(
            group.copy(currency = currency.name, fxRate = groupRate(currency, request.fxRate), updatedAt = Instant.now())
        )
        return view(saved, viewerUserId = ownerUserId)
    }

    private fun groupRate(currency: SupportedCurrency, raw: String?): BigDecimal? =
        raw?.takeIf { currency != SupportedCurrency.MYR }?.let { FinancialDecimalPolicy.parseFxRate(it) }

    /** Adds someone who has no phone with them. The group's owner picks for them on each receipt. */
    @Transactional
    suspend fun addNamedMember(ownerUserId: UUID, groupId: UUID, request: AddSplitGroupMemberRequest): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        if (group.status != "open") throw BillClosedException()
        addNamed(group, request.displayName)
        return view(group, viewerUserId = ownerUserId)
    }

    private suspend fun addNamed(group: SplitGroup, name: String) {
        saveMember(
            group,
            SplitGroupMember(
                groupId = requireNotNull(group.id),
                displayName = billSplitService.personName(name),
                memberToken = tokenService.newParticipantToken()
            )
        )
    }

    /** Takes out someone the owner added by name. What they had on each receipt is free to pick again. */
    @Transactional
    suspend fun removeNamedMember(ownerUserId: UUID, groupId: UUID, memberId: UUID): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        if (group.status != "open") throw BillClosedException()
        val member = members.findById(memberId)?.takeIf { it.groupId == groupId } ?: throw ParticipantNotFoundException()
        val bills = groupBills.findByGroupIdOrderByCreatedAtAsc(groupId).toList()
        if (!member.isRemovable(bills)) throw BillValidationException("Only someone you added, who paid for nothing, can be removed")
        for (bill in bills) {
            val billId = requireNotNull(bill.id)
            val locked = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: continue
            billParticipantRepository.findByBillIdAndGroupMemberId(billId, memberId)?.let { billSplitService.dropParticipant(locked, it) }
        }
        members.delete(member)
        return view(group, viewerUserId = ownerUserId)
    }

    /** Someone the owner added by name: they never joined on their own phone or account, and no receipt says they paid. */
    private fun SplitGroupMember.isRemovable(bills: List<Bill>): Boolean =
        joinKeyHash == null && linkedUserId == null && bills.none { it.paidByMemberId == id }

    suspend fun list(ownerUserId: UUID): List<SplitGroupSummaryResponse> =
        groups.findByOwnerUserIdOrderByCreatedAtDesc(ownerUserId).toList().map { group ->
            val groupId = requireNotNull(group.id)
            SplitGroupSummaryResponse(
                id = groupId,
                name = group.name,
                status = group.status,
                currency = group.currency,
                memberCount = members.findByGroupIdOrderByJoinedAtAsc(groupId).toList().size,
                billCount = groupBills.findByGroupIdOrderByCreatedAtAsc(groupId).toList().size,
                createdAt = group.createdAt
            )
        }

    suspend fun get(ownerUserId: UUID, groupId: UUID): SplitGroupResponse {
        val group = groups.findByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        return view(group, viewerUserId = ownerUserId)
    }

    @Transactional
    suspend fun addBill(ownerUserId: UUID, groupId: UUID, request: AddGroupBillRequest): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        val bill = billRepository.lockByIdAndOwnerUserId(request.billId, ownerUserId) ?: throw BillNotFoundException()
        if (bill.groupId == groupId) return view(group, viewerUserId = ownerUserId) // retry-safe
        if (group.status != "open") throw BillClosedException()
        if (bill.groupId != null) throw BillValidationException("Bill already belongs to another group")
        if (bill.status != "active") throw BillValidationException("Only an active bill can join a group")
        if (bill.currency != group.currency) throw BillValidationException("Bill currency must match the group")
        if (billParticipantRepository.findByBillIdOrderByJoinedAtAsc(requireNotNull(bill.id)).toList().isNotEmpty()) {
            throw BillValidationException("Bill already has guests; add a fresh bill to the group")
        }
        val groupMembers = members.findByGroupIdOrderByJoinedAtAsc(groupId).toList()
        val payer = request.paidByMemberId ?: ownerMemberId(groupMembers, ownerUserId)
        requireMember(groupMembers, payer)

        // The owner's QR would tell guests to pay the owner; in a group, settle-up decides who pays whom.
        var current = billRepository.save(bill.copy(groupId = groupId, paidByMemberId = payer, paymentQrProfileId = null))
        for (member in groupMembers) current = billSplitService.addGroupMemberParticipant(current, member)
        return view(group, viewerUserId = ownerUserId)
    }

    @Transactional
    suspend fun setPayer(ownerUserId: UUID, groupId: UUID, billId: UUID, request: SetGroupBillPayerRequest): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        if (group.status != "open") throw BillClosedException()
        val bill = billRepository.lockByIdAndOwnerUserId(billId, ownerUserId) ?: throw BillNotFoundException()
        if (bill.groupId != groupId) throw BillNotFoundException()
        requireMember(members.findByGroupIdOrderByJoinedAtAsc(groupId).toList(), request.paidByMemberId)
        // Payer is not part of item allocation, so the bill's allocation version stays as it is.
        if (bill.paidByMemberId != request.paidByMemberId) {
            billRepository.save(bill.copy(paidByMemberId = request.paidByMemberId))
        }
        return view(group, viewerUserId = ownerUserId)
    }

    @Transactional
    suspend fun setOpen(ownerUserId: UUID, groupId: UUID, open: Boolean): SplitGroupResponse {
        deletionGuard.ensureActiveSuspend(ownerUserId)
        val group = groups.lockByIdAndOwnerUserId(groupId, ownerUserId) ?: throw BillNotFoundException()
        val target = if (open) "open" else "closed"
        if (group.status == target) return view(group, viewerUserId = ownerUserId)
        if (open) groupBills.moveGroupBillStatus(groupId, "closed", "active")
        else groupBills.moveGroupBillStatus(groupId, "active", "closed")
        val saved = groups.save(group.copy(status = target, updatedAt = Instant.now()))
        return view(saved, viewerUserId = ownerUserId)
    }

    suspend fun getGuest(shareToken: String, memberToken: String?): SplitGroupResponse {
        val group = groups.findByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        val viewer = memberToken?.let { token ->
            members.findByMemberToken(token)?.takeIf { it.groupId == group.id } ?: throw ParticipantNotFoundException()
        }
        return view(group, viewerMemberId = viewer?.id)
    }

    @Transactional
    suspend fun joinGuest(shareToken: String, request: JoinBillRequest, idempotencyKey: String): JoinSplitGroupResponse {
        val group = groups.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        if (group.status != "open") throw BillClosedException()
        val groupId = requireNotNull(group.id)
        val displayName = request.displayName.trim()
        if (displayName.isBlank()) throw BillValidationException("Member display name must not be blank")
        val keyHash = billSplitService.hashJoinKey(idempotencyKey)
        val requestHash = billSplitService.sha256("group.join.v1|${displayName.toByteArray(Charsets.UTF_8).size}:$displayName")
        members.findByGroupIdAndJoinKeyHash(groupId, keyHash)?.let { existing ->
            if (existing.joinRequestHash != requestHash) throw BillJoinIdempotencyConflictException()
            return JoinSplitGroupResponse(existing.memberToken, view(group, viewerMemberId = existing.id))
        }
        return addMember(
            group,
            SplitGroupMember(
                groupId = groupId,
                displayName = displayName,
                memberToken = tokenService.newParticipantToken(),
                joinKeyHash = keyHash,
                joinRequestHash = requestHash
            )
        )
    }

    /** Joins as the signed-in user. The group's owner, or anyone already in it, gets their own place back. */
    @Transactional
    suspend fun joinAsUser(userId: UUID, shareToken: String): JoinSplitGroupResponse {
        deletionGuard.ensureActiveSuspend(userId)
        val group = groups.lockByShareToken(shareToken) ?: throw GuestBillNotFoundException()
        val groupId = requireNotNull(group.id)
        members.findByGroupIdAndLinkedUserId(groupId, userId)?.let {
            return JoinSplitGroupResponse(it.memberToken, view(group, viewerMemberId = it.id))
        }
        if (group.status != "open") throw BillClosedException()
        return addMember(
            group,
            SplitGroupMember(
                groupId = groupId,
                displayName = billSplitService.accountName(userId),
                memberToken = tokenService.newParticipantToken(),
                linkedUserId = userId
            )
        )
    }

    private suspend fun addMember(group: SplitGroup, newMember: SplitGroupMember): JoinSplitGroupResponse {
        val member = saveMember(group, newMember)
        return JoinSplitGroupResponse(member.memberToken, view(group, viewerMemberId = member.id))
    }

    private suspend fun saveMember(group: SplitGroup, newMember: SplitGroupMember): SplitGroupMember {
        val groupId = requireNotNull(group.id)
        val member = members.save(newMember)
        for (bill in groupBills.findByGroupIdOrderByCreatedAtAsc(groupId).toList()) {
            // Lock each bill so a concurrent claim cannot interleave with the allocation rewrite.
            val locked = billRepository.lockByIdAndOwnerUserId(requireNotNull(bill.id), group.ownerUserId) ?: continue
            billSplitService.addGroupMemberParticipant(locked, member)
        }
        return member
    }

    private suspend fun view(group: SplitGroup, viewerUserId: UUID? = null, viewerMemberId: UUID? = null): SplitGroupResponse {
        val groupId = requireNotNull(group.id)
        val groupMembers = members.findByGroupIdOrderByJoinedAtAsc(groupId).toList()
        val bills = groupBills.findByGroupIdOrderByCreatedAtAsc(groupId).toList()
        val participants = groupBills.findGroupParticipants(groupId).toList().filter { it.groupMemberId != null }
        val viewerId = viewerMemberId ?: groupMembers.firstOrNull { viewerUserId != null && it.linkedUserId == viewerUserId }?.id
        val memberIds = groupMembers.map { requireNotNull(it.id) }
        val byBill = participants.groupBy { it.billId }

        val settlement = SettlementCalculator.settle(
            memberIds,
            bills.mapNotNull { bill ->
                val payer = bill.paidByMemberId ?: return@mapNotNull null
                SettlementBill(payer, byBill[bill.id].orEmpty().associate { requireNotNull(it.groupMemberId) to it.totalOwed })
            }
        )
        val billResponses = bills.map { bill ->
            val billParticipants = byBill[bill.id].orEmpty()
            SplitGroupBillResponse(
                billId = requireNotNull(bill.id),
                shareToken = bill.shareToken,
                merchantName = bill.merchantName,
                status = bill.status,
                totalAmount = bill.totalAmount.toPlainString(),
                discountAmount = bill.discountAmount.toPlainString(),
                claimedTotal = billParticipants.sumOf { it.totalOwed - it.rounding }.setScale(4).toPlainString(),
                paidByMemberId = bill.paidByMemberId,
                expiresAt = bill.expiresAt,
                createdAt = bill.createdAt,
                viewerParticipantToken = billParticipants.firstOrNull { viewerId != null && it.groupMemberId == viewerId }?.participantToken
            )
        }
        val unclaimed = bills.sumOf { bill -> bill.totalAmount - byBill[bill.id].orEmpty().sumOf { it.totalOwed - it.rounding } }
        return SplitGroupResponse(
            id = groupId,
            name = group.name,
            status = group.status,
            currency = group.currency,
            fxRate = group.fxRate?.toPlainString(),
            shareToken = group.shareToken,
            members = groupMembers.map {
                SplitGroupMemberResponse(
                    id = requireNotNull(it.id),
                    displayName = it.displayName,
                    isOwner = it.linkedUserId == group.ownerUserId,
                    isViewer = it.id == viewerId,
                    removable = it.isRemovable(bills)
                )
            },
            bills = billResponses,
            balances = settlement.balances.map {
                SplitGroupBalanceResponse(it.memberId, it.paid.toPlainString(), it.owed.toPlainString(), it.net.toPlainString())
            },
            transfers = settlement.transfers.map {
                SplitGroupTransferResponse(it.fromMemberId, it.toMemberId, it.amount.toPlainString())
            },
            unclaimedTotal = unclaimed.max(BigDecimal.ZERO).setScale(4).toPlainString()
        )
    }

    private fun ownerMemberId(groupMembers: List<SplitGroupMember>, ownerUserId: UUID): UUID =
        groupMembers.firstOrNull { it.linkedUserId == ownerUserId }?.id ?: throw BillValidationException("Group has no owner member")

    private fun requireMember(groupMembers: List<SplitGroupMember>, memberId: UUID) {
        if (groupMembers.none { it.id == memberId }) throw BillValidationException("Payer must be a member of this group")
    }
}
