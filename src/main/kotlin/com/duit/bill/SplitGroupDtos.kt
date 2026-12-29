package com.duit.bill

import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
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
    val ownerDisplayName: String? = null,
    @get:Schema(description = "ISO 4217 code every receipt in the group must use. Defaults to MYR.", example = "THB")
    val currency: String? = null,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @get:Schema(description = "MYR per unit of the group's currency. Only fills in the rate later, when someone records their share. Ignored for MYR.")
    val fxRate: String? = null,
    @field:Size(max = 50)
    @get:Schema(description = "People to add by name. Anyone else can still join from the link.")
    val memberNames: List<String> = emptyList()
)

data class UpdateSplitGroupRequest(
    @field:NotBlank
    @get:Schema(description = "ISO 4217 code. Can change only while the group has no receipts.", example = "THB")
    val currency: String,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @get:Schema(description = "MYR per unit of currency. Leave it out to clear it. Ignored for MYR.")
    val fxRate: String? = null
)

data class AddSplitGroupMemberRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 120)
    @get:Schema(minLength = 1, maxLength = 120, description = "Name of someone without a phone. The group's owner picks their items.")
    val displayName: String
)

data class AddGroupBillRequest(
    val billId: UUID,
    @get:Schema(description = "Member who paid this bill. Defaults to the group owner.")
    val paidByMemberId: UUID? = null
)

data class SetGroupBillPayerRequest(val paidByMemberId: UUID)

data class RecordGroupPaymentRequest(
    val fromMemberId: UUID,
    val toMemberId: UUID,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "The amount the owner saw. It must match one of the group's current transfers.")
    val amount: String
)

data class RecordGroupSharesRequest(
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "MYR per unit of the group's currency. Needed when it is not MYR and the owner gave no rate.")
    val fxRate: String? = null
)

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
    val isViewer: Boolean,
    @get:Schema(description = "Added by name and not a payer, so the group's owner can take them out again.")
    val removable: Boolean = false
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
    @get:Schema(description = "Paid minus owed, after payments already made. Positive: the group owes this member. Negative: this member owes the group.")
    val net: String
)

data class SplitGroupTransferResponse(val fromMemberId: UUID, val toMemberId: UUID, val amount: String)

data class SplitGroupPaymentResponse(
    val id: UUID,
    val fromMemberId: UUID,
    val toMemberId: UUID,
    val amount: String,
    val createdAt: Instant
)

data class SplitGroupResponse(
    val id: UUID,
    val name: String,
    val status: String,
    val currency: String,
    @get:Schema(description = "MYR per unit of currency, if the owner gave one.")
    val fxRate: String?,
    val shareToken: String,
    val members: List<SplitGroupMemberResponse>,
    val bills: List<SplitGroupBillResponse>,
    val balances: List<SplitGroupBalanceResponse>,
    val transfers: List<SplitGroupTransferResponse>,
    @get:Schema(description = "What members have already paid each other, oldest first. Transfers leave these out.")
    val payments: List<SplitGroupPaymentResponse>,
    @get:Schema(description = "The viewer's shares that are not in their own expenses yet. Zero for someone without an account.")
    val viewerUnrecordedShare: String,
    @get:Schema(description = "Sum of every bill total not yet claimed by anyone. Settle-up ignores it until it is claimed.")
    val unclaimedTotal: String
)

data class JoinSplitGroupResponse(
    val memberToken: String,
    val group: SplitGroupResponse
)
