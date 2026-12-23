package com.duit.bill

import com.duit.common.validation.NoDuplicateUuids
import com.duit.financial.StrictDecimalStringDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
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
    val sourceTransactionId: UUID? = null
)

/** One row of the owner's split history (GET /bills). Mirrored by BillSummaryResponse in duit-web. */
data class BillSummaryResponse(
    val id: UUID,
    val merchantName: String?,
    val status: String,
    val currency: String,
    val totalAmount: String,
    @get:Schema(description = "Other people on the bill. The owner's own row is not counted.")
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
    @field:Schema(description = "Units of this line taken by claims that name a quantity. Shared claims are not counted here.")
    val claimedQuantity: String = "0.0000"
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
    @get:Schema(description = "The bill owner's own items, so there is nothing for them to pay back.")
    val isOwner: Boolean = false
)

data class BillParticipantItemResponse(
    val itemId: UUID,
    val itemName: String,
    val allocatedAmount: String,
    @field:Schema(description = "How many units this person claimed, or null when they share the line equally.")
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

data class SelectBillItemsRequest(
    @field:NotBlank
    @field:Size(min = 1, max = 128)
    @get:Schema(minLength = 1, maxLength = 128, description = "Opaque guest participant capability token.")
    val participantToken: String,
    @field:NoDuplicateUuids
    @field:Schema(description = "Complete replacement set of selected item IDs. Empty array is valid and means the participant claims no items.")
    val itemIds: List<UUID> = emptyList(),
    @field:Schema(description = "Optional units per selected item, as decimal strings. An item left out is shared equally with the other sharers.")
    val quantities: Map<UUID, String> = emptyMap(),
    val expectedAllocationVersion: Long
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
    val inExpenses: Boolean = false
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
    val expectedAllocationVersion: Long
)

data class BillPaymentQrProfileRequest(
    val paymentQrProfileId: UUID?,
    val expectedAllocationVersion: Long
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

private const val BILL_DECIMAL = "^[0-9]{1,8}([.][0-9]{1,4})?$"

data class SetBillDiscountRequest(
    @field:Pattern(regexp = BILL_DECIMAL)
    @field:JsonDeserialize(using = StrictDecimalStringDeserializer::class)
    @field:Schema(description = "Taken off the whole bill after tax and service. Replaces any earlier discount; 0 removes it.")
    val discountAmount: String,
    val expectedAllocationVersion: Long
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
    @field:Valid @field:Size(min = 1, max = 200) val items: List<ReviewedBillItem>
)
