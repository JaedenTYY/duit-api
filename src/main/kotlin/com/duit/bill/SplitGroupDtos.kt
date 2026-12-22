package com.duit.bill

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class CreateSplitGroupRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 120)
    @get:Schema(minLength = 1, maxLength = 120, description = "Group or event name, e.g. Penang trip.")
    val name: String,
    @field:Size(max = 120)
    @get:Schema(maxLength = 120, description = "How the owner appears to the group. Defaults to Owner.")
    val ownerDisplayName: String? = null
)

data class AddGroupBillRequest(
    val billId: UUID,
    @get:Schema(description = "Member who paid this bill. Defaults to the group owner.")
    val paidByMemberId: UUID? = null
)

data class SetGroupBillPayerRequest(val paidByMemberId: UUID)

data class SplitGroupSummaryResponse(
    val id: UUID,
    val name: String,
    val status: String,
    val currency: String,
    val memberCount: Int,
    val billCount: Int,
    val createdAt: Instant
)

data class SplitGroupMemberResponse(
    val id: UUID,
    val displayName: String,
    val isOwner: Boolean,
    @get:Schema(description = "True for the member this response was built for (the owner, or the guest holding X-Member-Token).")
    val isViewer: Boolean
)

data class SplitGroupBillResponse(
    val billId: UUID,
    val shareToken: String,
    val merchantName: String?,
    val status: String,
    val totalAmount: String,
    val discountAmount: String,
    @get:Schema(description = "Value members have claimed so far. Only this part counts in settle-up.")
    val claimedTotal: String,
    val paidByMemberId: UUID?,
    val expiresAt: Instant,
    val createdAt: Instant,
    @get:Schema(description = "The viewer's participant token for this bill, used with the guest bill item routes.")
    val viewerParticipantToken: String?
)

data class SplitGroupBalanceResponse(
    val memberId: UUID,
    val paid: String,
    val owed: String,
    @get:Schema(description = "Positive: the group owes this member. Negative: this member owes the group.")
    val net: String
)

data class SplitGroupTransferResponse(val fromMemberId: UUID, val toMemberId: UUID, val amount: String)

data class SplitGroupResponse(
    val id: UUID,
    val name: String,
    val status: String,
    val currency: String,
    val shareToken: String,
    val members: List<SplitGroupMemberResponse>,
    val bills: List<SplitGroupBillResponse>,
    val balances: List<SplitGroupBalanceResponse>,
    val transfers: List<SplitGroupTransferResponse>,
    @get:Schema(description = "Sum of every bill total not yet claimed by anyone. Settle-up ignores it until it is claimed.")
    val unclaimedTotal: String
)

data class JoinSplitGroupResponse(
    val memberToken: String,
    val group: SplitGroupResponse
)
