package com.duit.bill

import kotlinx.coroutines.flow.Flow
import org.springframework.data.r2dbc.repository.Modifying
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface BillRepository : CoroutineCrudRepository<Bill, UUID> {
    suspend fun findByIdAndOwnerUserId(id: UUID, ownerUserId: UUID): Bill?
    suspend fun findByOwnerUserIdAndSourceReceiptId(ownerUserId: UUID, sourceReceiptId: UUID): Bill?
    suspend fun findByOwnerUserIdAndSourceTransactionId(ownerUserId: UUID, sourceTransactionId: UUID): Bill?
    suspend fun findByShareToken(shareToken: String): Bill?

    @Query("SELECT * FROM bills WHERE id = :id AND owner_user_id = :ownerUserId FOR UPDATE")
    suspend fun lockByIdAndOwnerUserId(id: UUID, ownerUserId: UUID): Bill?

    @Query("SELECT * FROM bills WHERE share_token = :shareToken FOR UPDATE")
    suspend fun lockByShareToken(shareToken: String): Bill?
}

interface BillItemRepository : CoroutineCrudRepository<BillItem, UUID> {
    fun findByBillIdOrderByCreatedAtAsc(billId: UUID): Flow<BillItem>

    @Query("SELECT * FROM bill_items WHERE id = :id AND bill_id = :billId")
    suspend fun findByIdAndBillId(id: UUID, billId: UUID): BillItem?
}

interface BillParticipantRepository : CoroutineCrudRepository<BillParticipant, UUID> {
    fun findByBillIdOrderByJoinedAtAsc(billId: UUID): Flow<BillParticipant>
    suspend fun findByParticipantToken(participantToken: String): BillParticipant?
    suspend fun findByIdAndBillId(id: UUID, billId: UUID): BillParticipant?
    suspend fun findByBillIdAndJoinKeyHash(billId: UUID, joinKeyHash: String): BillParticipant?
    suspend fun findByBillIdAndLinkedUserId(billId: UUID, linkedUserId: UUID): BillParticipant?
    suspend fun findByBillIdAndGroupMemberId(billId: UUID, groupMemberId: UUID): BillParticipant?
}

interface BillItemClaimRepository : CoroutineCrudRepository<BillItemClaim, UUID> {
    fun findByParticipantId(participantId: UUID): Flow<BillItemClaim>

    @Query("""
        SELECT bic.* FROM bill_item_claims bic
        JOIN bill_participants bp ON bp.id = bic.participant_id
        WHERE bp.bill_id = :billId
    """)
    fun findByBillId(billId: UUID): Flow<BillItemClaim>

    @Query("DELETE FROM bill_item_claims WHERE participant_id = :participantId")
    @Modifying
    suspend fun deleteByParticipantId(participantId: UUID)
}

interface PaymentQrProfileRepository : CoroutineCrudRepository<PaymentQrProfile, UUID> {
    fun findByUserIdOrderByCreatedAtDesc(userId: UUID): Flow<PaymentQrProfile>
    suspend fun findByIdAndUserId(id: UUID, userId: UUID): PaymentQrProfile?
    suspend fun findFirstByUserIdAndIsDefaultTrue(userId: UUID): PaymentQrProfile?

    @Query("UPDATE payment_qr_profiles SET is_default = FALSE WHERE user_id = :userId")
    @Modifying
    suspend fun clearDefaultForUser(userId: UUID)
}
