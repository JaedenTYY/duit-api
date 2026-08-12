package com.duit.bill

import org.springframework.data.annotation.Id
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
    @Column("total_amount") val totalAmount: BigDecimal,
    @Column("expires_at") val expiresAt: Instant,
    @Column("payment_qr_profile_id") val paymentQrProfileId: UUID? = null,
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
    @Column("created_at") val createdAt: Instant = Instant.now()
)

@Table("bill_participants")
data class BillParticipant(
    @Id val id: UUID? = null,
    @Column("bill_id") val billId: UUID,
    @Column("display_name") val displayName: String,
    @Column("participant_token") val participantToken: String,
    @Column("subtotal_share") val subtotalShare: BigDecimal = BigDecimal.ZERO,
    @Column("tax_share") val taxShare: BigDecimal = BigDecimal.ZERO,
    @Column("service_charge_share") val serviceChargeShare: BigDecimal = BigDecimal.ZERO,
    @Column("total_owed") val totalOwed: BigDecimal = BigDecimal.ZERO,
    @Column("is_paid") val isPaid: Boolean = false,
    @Column("joined_at") val joinedAt: Instant = Instant.now(),
    @Column("updated_at") val updatedAt: Instant = Instant.now()
)

@Table("bill_item_claims")
data class BillItemClaim(
    @Id val id: UUID? = null,
    @Column("participant_id") val participantId: UUID,
    @Column("bill_item_id") val billItemId: UUID,
    @Column("bill_id") val billId: UUID,
    @Column("allocated_amount") val allocatedAmount: BigDecimal = BigDecimal.ZERO,
    @Column("selected_at") val selectedAt: Instant = Instant.now()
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
