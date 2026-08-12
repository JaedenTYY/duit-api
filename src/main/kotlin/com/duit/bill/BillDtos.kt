package com.duit.bill

import jakarta.validation.constraints.NotBlank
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
    val totalAmount: String,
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
    val participants: List<BillParticipantResponse> = emptyList()
)

data class BillItemResponse(
    val id: UUID,
    val name: String,
    val quantity: String,
    val unitPrice: String,
    val lineTotal: String,
    val claimantCount: Int = 0
)

data class BillParticipantResponse(
    val id: UUID,
    val displayName: String,
    val subtotalShare: String,
    val taxShare: String,
    val serviceChargeShare: String,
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
    val selectedItems: List<BillParticipantItemResponse>
)

data class BillParticipantItemResponse(
    val itemId: UUID,
    val itemName: String,
    val allocatedAmount: String
)

data class GuestBillResponse(
    val merchantName: String?,
    val status: String,
    val currency: String,
    val subtotal: String,
    val taxAmount: String,
    val serviceCharge: String,
    val totalAmount: String,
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
    @field:Size(max = 120)
    val displayName: String
)

data class JoinBillResponse(
    val participantToken: String,
    val summary: GuestBillSummaryResponse
)

data class SelectBillItemsRequest(
    @field:NotBlank
    val participantToken: String,
    val itemIds: List<UUID> = emptyList(),
    val expectedAllocationVersion: Long
)

data class GuestBillSummaryResponse(
    val displayName: String,
    val currency: String,
    val subtotalShare: String,
    val taxShare: String,
    val serviceChargeShare: String,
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
    val selectedItems: List<BillParticipantItemResponse>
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
    @field:Size(max = 50)
    val provider: String,
    @field:NotBlank
    @field:Size(max = 120)
    val displayName: String,
    val qrImageUrl: String?,
    val qrPayload: String?,
    val isDefault: Boolean = false
)

data class UpdatePaymentQrProfileRequest(
    @field:Size(max = 50)
    val provider: String?,
    @field:Size(max = 120)
    val displayName: String?,
    val qrImageUrl: String?,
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
