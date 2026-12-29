package com.duit.bill

import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class BillResponse(
    val id: UUID,
    val merchantName: String?,
    val shareToken: String,
    val status: String,
    val currency: String,
    val subtotal: String,
    val taxAmount: String,
    val serviceCharge: String,
    @field:Schema(description = "What was paid, after discountAmount.")
    val totalAmount: String,
    val discountAmount: String,
    val allocationVersion: Long,
    val lineAdjustment: String,
    val totalAdjustment: String,
    val unallocatedSubtotal: String,
    val unallocatedTax: String,
    val unallocatedServiceCharge: String,
    val unallocatedTotal: String,
    val expiresAt: Instant,
    val paymentQrProfile: PaymentQrProfileResponse?,
    val items: List<BillItemResponse>,
    val participants: List<BillParticipantResponse> = emptyList(),
    val sourceReceiptId: UUID? = null,
    val sourceTransactionId: UUID? = null,
    @field:Schema(description = "The group this bill is in. People and who paid are then set on the group.")
    val groupId: UUID? = null,
    @field:Schema(description = "Who paid, when it was not the bill's owner. Always null for a group's bill.")
    val payer: BillPayerResponse? = null,
    @field:Schema(description = "The owner's part of this bill is in their own expenses.")
    val inExpenses: Boolean = false
)

/** Whether the payer's saved QR is on the bill. Duit asks them first, so only `shown` comes with a picture. */
enum class PayerQrStatus { no_account, waiting, declined, shown }

data class BillPayerResponse(
    val participantId: UUID,
    val displayName: String,
    val qrStatus: PayerQrStatus,
    val paymentQrProfile: GuestPaymentQrProfileResponse?
)

/** One row of the owner's split history (GET /bills). Mirrored by BillSummaryResponse in duit-web. */
data class BillSummaryResponse(
    val id: UUID,
    val merchantName: String?,
    val status: String,
    val currency: String,
    val totalAmount: String,
    @get:Schema(description = "Everyone on the bill except whoever paid it.")
    val participantCount: Int,
    @get:Schema(description = "Joined people marked as paid.")
    val paidCount: Int,
    val createdAt: Instant
)

data class BillItemResponse(
    val id: UUID,
    val name: String,
    val quantity: String,
    val unitPrice: String,
    val lineTotal: String,
    val claimantCount: Int = 0,
    @field:Schema(description = "Shares of this line already taken. People sharing it equally are not counted here.")
    val claimedQuantity: String = "0.0000",
    @field:Schema(description = "How many shares the owner split this line into. Null: its own quantity counts.")
    val shareCount: Int? = null,
    @field:Schema(description = "Nobody else can pick this: every share is gone, or people marked as paid had all of it.")
    val taken: Boolean = false
)

data class BillParticipantResponse(
    val id: UUID,
    val displayName: String,
    val subtotalShare: String,
    val taxShare: String,
    val serviceChargeShare: String,
    val discountShare: String,
    val totalOwed: String,
    val lineAdjustmentShare: String,
    val totalAdjustmentShare: String,
    val allocationVersion: Long,
    val isPaid: Boolean,
    val paidAt: Instant?,
    val paidAmount: String?,
    val paidAllocationVersion: Long?,
    val joinedAt: Instant,
    val updatedAt: Instant,
    val selectedItems: List<BillParticipantItemResponse>,
    @get:Schema(description = "The bill owner's own row.")
    val isOwner: Boolean = false,
    @get:Schema(description = "Joined with a Duit account, so they can be asked to show their saved QR.")
    val onDuit: Boolean = false,
    @get:Schema(description = "The owner added this person by name, so the owner can take them off again.")
    val removable: Boolean = false
)

data class BillParticipantItemResponse(
    val itemId: UUID,
    val itemName: String,
    val allocatedAmount: String,
    @field:Schema(description = "How many shares this person has, or null when they share the line equally.")
    val quantity: String? = null
)

data class GuestBillResponse(
    val merchantName: String?,
    val status: String,
    val currency: String,
    val subtotal: String,
    val taxAmount: String,
    val serviceCharge: String,
    @field:Schema(description = "What was paid, after discountAmount.")
    val totalAmount: String,
    val discountAmount: String,
    val allocationVersion: Long,
    val lineAdjustment: String,
    val totalAdjustment: String,
    val unallocatedSubtotal: String,
    val unallocatedTax: String,
    val unallocatedServiceCharge: String,
    val unallocatedTotal: String,
    val expiresAt: Instant,
    val paymentQrProfile: GuestPaymentQrProfileResponse?,
    val items: List<BillItemResponse>
)

data class JoinBillRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 120)
    @get:Schema(minLength = 1, maxLength = 120, description = "Participant display name. Blank names are rejected after normal request validation.")
    val displayName: String
)

data class JoinBillResponse(
    val participantToken: String,
    val summary: GuestBillSummaryResponse
)

data class PickBillItemRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 128)
    @get:Schema(minLength = 1, maxLength = 128, description = "Opaque guest participant capability token.")
    val participantToken: String,
    val itemId: UUID,
    @field:Min(0) @field:Max(100)
    @field:Schema(description = "How many shares of this item the person has now; 0 puts it back. A single dish is shared equally by everyone who picked it, so there it is 0 or 1.")
    val shares: Int,
    @field:Min(1) @field:Max(100)
    @field:Schema(description = "How many ways to split this item, for someone who has it. Never fewer than the shares people have. Left out, it stays as it is.")
    val shareCount: Int? = null
)

/** What changes on a guest's page while people pick. The full summary, with the QR to pay, is GET .../summary. */
data class GuestPicksResponse(
    @field:Schema(description = "The bill as everyone with the link sees it. paymentQrProfile is always left out here.")
    val bill: GuestBillResponse,
    val selectedItems: List<BillParticipantItemResponse>,
    val totalOwed: String,
    @get:Schema(description = "Marked as paid, so this person's items can no longer change.")
    val isPaid: Boolean,
    @get:Schema(description = "This person is signed in to Duit and the bill is in their expenses.")
    val inExpenses: Boolean
)

data class GuestBillSummaryResponse(
    val displayName: String,
    val currency: String,
    val subtotalShare: String,
    val taxShare: String,
    val serviceChargeShare: String,
    val discountShare: String,
    val totalOwed: String,
    val lineAdjustmentShare: String,
    val totalAdjustmentShare: String,
    val allocationVersion: Long,
    val unallocatedSubtotal: String,
    val unallocatedTax: String,
    val unallocatedServiceCharge: String,
    val unallocatedTotal: String,
    val isPaid: Boolean,
    val paidAt: Instant?,
    val paidAmount: String?,
    val paidAllocationVersion: Long?,
    val paymentQrProfile: GuestPaymentQrProfileResponse?,
    val selectedItems: List<BillParticipantItemResponse>,
    @get:Schema(description = "This person is signed in to Duit and the bill is in their expenses.")
    val inExpenses: Boolean = false,
    @get:Schema(description = "Who paid, when it was not the person who created the bill.")
    val payer: GuestBillPayerResponse? = null,
    @get:Schema(description = "MYR per unit of the bill's currency, as set on its group. Fills in the rate when this share is recorded.")
    val fxRate: String? = null
)

data class GuestBillPayerResponse(
    val displayName: String,
    @get:Schema(description = "The person this summary is for paid the bill. Only then are the next two fields filled in.")
    val isYou: Boolean,
    val qrStatus: PayerQrStatus? = null,
    @get:Schema(description = "Everyone else on the bill, with what they owe the payer.")
    val owedBy: List<GuestBillOwedResponse> = emptyList()
)

data class GuestBillOwedResponse(val displayName: String, val totalOwed: String, val isPaid: Boolean)

data class PayerQrRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 128)
    @get:Schema(minLength = 1, maxLength = 128, description = "Opaque guest participant capability token.")
    val participantToken: String,
    @field:Schema(description = "true: show my saved payment QR to everyone on this bill. false: don't, or hide it again.")
    val show: Boolean
)

data class RecordShareRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 128)
    @get:Schema(minLength = 1, maxLength = 128, description = "Opaque guest participant capability token.")
    val participantToken: String,
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "MYR per unit of the bill's currency, as a plain decimal string. Required unless the bill is in MYR.")
    val fxRate: String? = null
)

data class MarkPaidRequest(
    val participantId: UUID,
    val isPaid: Boolean,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "What this person owes on the owner's screen. Required to mark as paid, and refused if it has changed since.")
    val amount: String? = null
)

data class AddBillParticipantRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 120)
    @get:Schema(minLength = 1, maxLength = 120, description = "Name of someone without a phone. The bill's owner picks their items.")
    val displayName: String
)

data class SetBillPayerRequest(
    @field:Schema(description = "Who paid the whole bill. Leave it out when the bill's owner did.")
    val participantId: UUID? = null
)

data class SetPayerQrRequest(
    @field:Size(max = MAX_QR_IMAGE_LENGTH)
    @field:Pattern(regexp = QR_DATA_URL)
    @field:Schema(description = "PNG, JPEG or WebP picture of the payer's own QR, as a data URL. Null takes it off again.")
    val qrImageUrl: String?
)

data class BillPaymentQrProfileRequest(
    val paymentQrProfileId: UUID?
)

data class CreatePaymentQrProfileRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 50)
    @get:Schema(minLength = 1, maxLength = 50)
    val provider: String,
    @field:NotBlank
    @field:Size(min = 1, max = 120)
    @get:Schema(minLength = 1, maxLength = 120)
    val displayName: String,
    val qrImageUrl: String?,
    val qrPayload: String?,
    @get:Schema(defaultValue = "false", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val isDefault: Boolean = false
)

data class UpdatePaymentQrProfileRequest(
    @field:Size(max = 50)
    @field:Schema(maxLength = 50, description = "When omitted or null, provider is unchanged.")
    val provider: String?,
    @field:Size(max = 120)
    @field:Schema(maxLength = 120, description = "When omitted or null, displayName is unchanged.")
    val displayName: String?,
    @field:Schema(description = "When omitted or null, qrImageUrl is unchanged; null does not clear the existing value.")
    val qrImageUrl: String?,
    @field:Schema(description = "When omitted or null, qrPayload is unchanged; null does not clear the existing value.")
    val qrPayload: String?,
    val isDefault: Boolean?
)

data class PaymentQrProfileResponse(
    val id: UUID,
    val provider: String,
    val displayName: String,
    val qrImageUrl: String?,
    val qrPayload: String?,
    val isDefault: Boolean,
    val createdAt: Instant
)

data class GuestPaymentQrProfileResponse(
    val provider: String,
    val displayName: String,
    val qrImageUrl: String?,
    val qrPayload: String?
)

internal const val BILL_DECIMAL = "^[0-9]{1,8}([.][0-9]{1,4})?$"

data class SetBillDiscountRequest(
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "Taken off the whole bill after tax and service. Replaces any earlier discount; 0 removes it.")
    val discountAmount: String
)

data class ReviewedBillItem(
    @field:NotBlank @field:Size(max = 255) val name: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val quantity: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val unitPrice: String
)

data class ReviewedBillRequest(
    val extractionId: UUID,
    @field:Size(max = 255) val merchantName: String?,
    val currency: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val subtotal: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val tax: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val serviceCharge: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val total: String,
    @field:Valid @field:Size(min = 1, max = 200) val items: List<ReviewedBillItem>,
    @field:Schema(description = "Group to put the new split in, in the same step.")
    val groupId: UUID? = null
)

data class UpdateBillItemRequest(
    val itemId: UUID,
    @field:Size(max = 255) val name: String? = null,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "New price of the whole line, not of one unit.")
    val lineTotal: String? = null,
    @field:Min(1) @field:Max(100)
    @field:Schema(description = "How many shares to split this line into.")
    val shareCount: Int? = null,
    @field:Schema(description = "Shares per participant ID for the people whose part changes; 0 takes them off. Everyone else keeps theirs. When people have more shares than the line, it is split into that many.")
    val shares: Map<UUID, Int>? = null
)

data class AddBillItemRequest(
    @field:NotBlank @field:Size(max = 255) val name: String,
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    val lineTotal: String
)

data class UpdateBillItemsRequest(
    @field:Valid @field:Size(min = 1, max = 200)
    @field:Schema(description = "Saved together or not at all. Anything left out of an item stays as it is.")
    val items: List<UpdateBillItemRequest>
)
