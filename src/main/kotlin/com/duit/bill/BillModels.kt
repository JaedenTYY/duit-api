package com.duit.bill

import org.springframework.data.annotation.Id
import org.springframework.data.annotation.ReadOnlyProperty
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("bills")
data class Bill(
    @Id val id: UUID? = null,
    @Column("owner_user_id") val ownerUserId: UUID,
    @Column("merchant_name") val merchantName: String?,
    @Column("share_token") val shareToken: String,
    val status: String = "active",
    val currency: String = "MYR",
    val subtotal: BigDecimal,
    @Column("tax_amount") val taxAmount: BigDecimal = BigDecimal.ZERO,
    @Column("service_charge") val serviceCharge: BigDecimal = BigDecimal.ZERO,
    // What was paid, after discountAmount.
    @Column("total_amount") val totalAmount: BigDecimal,
    @Column("discount_amount") val discountAmount: BigDecimal = BigDecimal("0.0000"),
    @Column("expires_at") val expiresAt: Instant,
    @Column("payment_qr_profile_id") val paymentQrProfileId: UUID? = null,
    @Column("allocation_version") val allocationVersion: Long = 0,
    @Column("source_receipt_id") val sourceReceiptId: UUID? = null,
    @Column("source_transaction_id") val sourceTransactionId: UUID? = null,
    @Column("source_transaction_occurred_at") val sourceTransactionOccurredAt: Instant? = null,
    @Column("group_id") val groupId: UUID? = null,
    @Column("paid_by_member_id") val paidByMemberId: UUID? = null,
    // Who paid an ordinary bill; null: its owner.
    @Column("paid_by_participant_id") val paidByParticipantId: UUID? = null,
    // The payer's account once they agreed to show their saved QR on this bill.
    @Column("payer_qr_user_id") val payerQrUserId: UUID? = null,
    @Column("payer_qr_declined") val payerQrDeclined: Boolean = false,
    @Column("created_at") val createdAt: Instant = Instant.now(),
    @Column("updated_at") val updatedAt: Instant = Instant.now()
)

@Table("bill_items")
data class BillItem(
    @Id val id: UUID? = null,
    @Column("bill_id") val billId: UUID,
    val name: String,
    val quantity: BigDecimal,
    @Column("unit_price") val unitPrice: BigDecimal,
    @Column("line_total") val lineTotal: BigDecimal,
    // How many shares the owner split this line into; null: its own quantity counts.
    @Column("share_count") val shareCount: Int? = null,
    @Column("created_at") val createdAt: Instant = Instant.now()
)

@Table("bill_participants")
data class BillParticipant(
    @Id val id: UUID? = null,
    @Column("bill_id") val billId: UUID,
    @Column("display_name") val displayName: String,
    @Column("participant_token") val participantToken: String,
    @Column("subtotal_share") val subtotalShare: BigDecimal = BigDecimal("0.0000"),
    @Column("tax_share") val taxShare: BigDecimal = BigDecimal("0.0000"),
    @Column("service_charge_share") val serviceChargeShare: BigDecimal = BigDecimal("0.0000"),
    @Column("total_owed") val totalOwed: BigDecimal = BigDecimal("0.0000"),
    // Part of totalOwed: what rounding up to the next 5 sen added.
    val rounding: BigDecimal = BigDecimal("0.0000"),
    @Column("is_paid") val isPaid: Boolean = false,
    @Column("paid_at") val paidAt: Instant? = null,
    @Column("paid_amount") val paidAmount: BigDecimal? = null,
    @Column("paid_allocation_version") val paidAllocationVersion: Long? = null,
    @Column("join_key_hash") val joinKeyHash: String? = null,
    @Column("join_request_hash") val joinRequestHash: String? = null,
    @Column("group_member_id") val groupMemberId: UUID? = null,
    // Written only by BillIntegrityRepository, so saving shares can never put back a link the database has cleared.
    @ReadOnlyProperty @Column("linked_user_id") val linkedUserId: UUID? = null,
    @ReadOnlyProperty @Column("expense_id") val expenseId: UUID? = null,
    @Column("joined_at") val joinedAt: Instant = Instant.now(),
    @Column("updated_at") val updatedAt: Instant = Instant.now()
)

@Table("bill_item_claims")
data class BillItemClaim(
    @Id val id: UUID? = null,
    @Column("participant_id") val participantId: UUID,
    @Column("bill_item_id") val billItemId: UUID,
    @Column("bill_id") val billId: UUID,
    @Column("allocated_amount") val allocatedAmount: BigDecimal = BigDecimal("0.0000"),
    @Column("selected_at") val selectedAt: Instant = Instant.now(),
    // null: shares the line equally with other sharers; a number: takes that many of its shares.
    @Column("quantity") val quantity: BigDecimal? = null
)

@Table("payment_qr_profiles")
data class PaymentQrProfile(
    @Id val id: UUID? = null,
    @Column("user_id") val userId: UUID,
    val provider: String,
    @Column("display_name") val displayName: String,
    @Column("qr_image_url") val qrImageUrl: String? = null,
    @Column("qr_payload") val qrPayload: String? = null,
    @Column("is_default") val isDefault: Boolean = false,
    @Column("created_at") val createdAt: Instant = Instant.now()
)
