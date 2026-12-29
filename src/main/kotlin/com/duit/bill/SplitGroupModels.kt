package com.duit.bill

import kotlinx.coroutines.flow.Flow
import org.springframework.data.annotation.Id
import org.springframework.data.r2dbc.repository.Modifying
import org.springframework.data.r2dbc.repository.Query
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Table("split_groups")
data class SplitGroup(
    @Id val id: UUID? = null,
    @Column("owner_user_id") val ownerUserId: UUID,
    val name: String,
    @Column("share_token") val shareToken: String,
    val status: String = "open",
    val currency: String = "MYR",
    // MYR per unit of currency, typed by the owner to fill in later forms. Shares are always kept in the group's currency.
    @Column("fx_rate") val fxRate: BigDecimal? = null,
    @Column("created_at") val createdAt: Instant = Instant.now(),
    @Column("updated_at") val updatedAt: Instant = Instant.now()
)

@Table("split_group_members")
data class SplitGroupMember(
    @Id val id: UUID? = null,
    @Column("group_id") val groupId: UUID,
    @Column("display_name") val displayName: String,
    @Column("member_token") val memberToken: String,
    @Column("linked_user_id") val linkedUserId: UUID? = null,
    @Column("join_key_hash") val joinKeyHash: String? = null,
    @Column("join_request_hash") val joinRequestHash: String? = null,
    @Column("joined_at") val joinedAt: Instant = Instant.now()
)

@Table("split_group_payments")
data class SplitGroupPayment(
    @Id val id: UUID? = null,
    @Column("group_id") val groupId: UUID,
    @Column("from_member_id") val fromMemberId: UUID,
    @Column("to_member_id") val toMemberId: UUID,
    val amount: BigDecimal,
    @Column("created_at") val createdAt: Instant = Instant.now()
)

interface SplitGroupPaymentRepository : CoroutineCrudRepository<SplitGroupPayment, UUID> {
    fun findByGroupIdOrderByCreatedAtAsc(groupId: UUID): Flow<SplitGroupPayment>
}

interface SplitGroupRepository : CoroutineCrudRepository<SplitGroup, UUID> {
    fun findByOwnerUserIdOrderByCreatedAtDesc(ownerUserId: UUID): Flow<SplitGroup>
    suspend fun findByIdAndOwnerUserId(id: UUID, ownerUserId: UUID): SplitGroup?
    suspend fun findByShareToken(shareToken: String): SplitGroup?

    @Query("SELECT * FROM split_groups WHERE id = :id AND owner_user_id = :ownerUserId FOR UPDATE")
    suspend fun lockByIdAndOwnerUserId(id: UUID, ownerUserId: UUID): SplitGroup?

    @Query("SELECT * FROM split_groups WHERE share_token = :shareToken FOR UPDATE")
    suspend fun lockByShareToken(shareToken: String): SplitGroup?
}

interface SplitGroupMemberRepository : CoroutineCrudRepository<SplitGroupMember, UUID> {
    fun findByGroupIdOrderByJoinedAtAsc(groupId: UUID): Flow<SplitGroupMember>
    suspend fun findByMemberToken(memberToken: String): SplitGroupMember?
    suspend fun findByGroupIdAndJoinKeyHash(groupId: UUID, joinKeyHash: String): SplitGroupMember?
    suspend fun findByGroupIdAndLinkedUserId(groupId: UUID, linkedUserId: UUID): SplitGroupMember?
}

interface SplitGroupBillRepository : CoroutineCrudRepository<Bill, UUID> {
    fun findByGroupIdOrderByCreatedAtAsc(groupId: UUID): Flow<Bill>

    @Query(
        """
        SELECT bp.* FROM bill_participants bp
        JOIN bills b ON b.id = bp.bill_id
        WHERE b.group_id = :groupId
        """
    )
    fun findGroupParticipants(groupId: UUID): Flow<BillParticipant>

    // Closing a group freezes claims on its bills through the existing bill status check.
    @Query("UPDATE bills SET status = :to, updated_at = NOW() WHERE group_id = :groupId AND status = :from")
    @Modifying
    suspend fun moveGroupBillStatus(groupId: UUID, from: String, to: String): Long
}
