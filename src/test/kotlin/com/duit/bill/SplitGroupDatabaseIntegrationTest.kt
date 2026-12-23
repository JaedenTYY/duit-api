package com.duit.bill

import com.duit.privacy.DeletionMarkerStore
import com.duit.transaction.TransactionService
import com.duit.transaction.UpdateTransactionRequest
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = ["spring.flyway.enabled=true"])
class SplitGroupDatabaseIntegrationTest {
    @Autowired private lateinit var databaseClient: DatabaseClient
    @Autowired private lateinit var groups: SplitGroupService
    @Autowired private lateinit var bills: BillSplitService
    @Autowired private lateinit var transactions: TransactionService
    @MockkBean private lateinit var deletionMarkerStore: DeletionMarkerStore

    @BeforeEach
    fun seed() = runBlocking {
        every { deletionMarkerStore.isMarked(any()) } returns Mono.just(false)
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(SEED_SQL).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `split history lists your own bills outside groups with who has paid`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Day out"))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        databaseClient.sql(
            """
            INSERT INTO bill_participants(bill_id,display_name,participant_token,total_owed,is_paid,paid_at,paid_amount,paid_allocation_version)
            VALUES
              ('40000000-0000-0000-0000-000000000002','Alex','history-token-alex',15.0000,true,NOW(),15.0000,1),
              ('40000000-0000-0000-0000-000000000002','Mei','history-token-mei',15.0000,false,NULL,NULL,NULL)
            """
        ).fetch().rowsUpdated().awaitSingle()

        val history = bills.listOwnerBills(OWNER)

        // The group's bill shows under the group, not here; ties on created_at fall back to id.
        assertThat(history.map { it.id }).containsExactly(BILL_3, BILL_2)
        val grab = history.single { it.id == BILL_2 }
        assertThat(grab.merchantName).isEqualTo("Grab")
        assertThat(grab.totalAmount).isEqualTo("30.0000")
        assertThat(grab.participantCount).isEqualTo(2)
        assertThat(grab.paidCount).isEqualTo(1)
        assertThat(history.single { it.id == BILL_3 }.participantCount).isZero()
        assertThat(bills.listOwnerBills(UUID.randomUUID())).isEmpty()
    }

    @Test
    fun `two bills with different payers settle into one transfer`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Day out"))
        val owner = created.members.single()
        assertThat(owner.isOwner).isTrue()
        assertThat(owner.displayName).isEqualTo("Owner")

        // Bill 1 is added before Alex joins, bill 2 after, so both participant paths run.
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        val joined = groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-1")
        val alex = joined.group.members.single { it.isViewer }
        assertThat(groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-1").memberToken)
            .isEqualTo(joined.memberToken)
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_2, paidByMemberId = alex.id))

        val ownerView = groups.get(OWNER, created.id)
        val alexView = groups.getGuest(created.shareToken, joined.memberToken)
        claim(ownerView, BILL_1, ITEM_A)
        claim(alexView, BILL_1, ITEM_B)
        claim(ownerView, BILL_2, ITEM_C)

        val settled = groups.get(OWNER, created.id)
        assertThat(settled.balances.associate { it.memberId to it.net })
            .containsEntry(owner.id, "10.0000")
            .containsEntry(alex.id, "-10.0000")
        assertThat(settled.transfers).containsExactly(SplitGroupTransferResponse(alex.id, owner.id, "10.0000"))
        assertThat(settled.unclaimedTotal).isEqualTo("0.0000")
        Unit
    }

    @Test
    fun `group rules protect the ledger`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Rules", ownerDisplayName = "Jae"))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        val shareToken = groups.get(OWNER, created.id).bills.single().shareToken
        assertThat(bills.getGuestBill(shareToken).paymentQrProfile).isNull()

        assertThrows<BillValidationException> {
            groups.setPayer(OWNER, created.id, BILL_1, SetGroupBillPayerRequest(UUID.randomUUID()))
        }
        assertThrows<BillValidationException> { bills.joinGuestBill(shareToken, JoinBillRequest("Stray"), "stray-1") }

        groups.setOpen(OWNER, created.id, open = false)
        assertThrows<BillClosedException> { groups.joinGuest(created.shareToken, JoinBillRequest("Late"), "late-1") }
        assertThrows<BillClosedException> { groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_2)) }
        assertThat(groups.get(OWNER, created.id).bills.single().status).isEqualTo("closed")

        assertThat(groups.setOpen(OWNER, created.id, open = true).bills.single().status).isEqualTo("active")
        Unit
    }

    @Test
    fun `members can claim part of a line and never more than it has`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Mamak"))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_3))
        val joined = groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-3")

        claim(groups.get(OWNER, created.id), BILL_3, ITEM_TEH, quantity = "2")
        val alexView = groups.getGuest(created.shareToken, joined.memberToken)
        assertThrows<BillItemOverClaimedException> { claim(alexView, BILL_3, ITEM_TEH, quantity = "2") }
        val alex = claim(alexView, BILL_3, ITEM_TEH, quantity = "1")

        assertThat(alex.totalOwed).isEqualTo("3.0000")
        assertThat(alex.selectedItems.single().quantity).isEqualTo("1.0000")
        val item = bills.getGuestBill(groups.get(OWNER, created.id).bills.single().shareToken).items.single()
        assertThat(item.claimedQuantity).isEqualTo("3.0000")
        Unit
    }

    @Test
    fun `a discount lowers every share and the linked expense, and can be replaced or removed`() = runBlocking {
        databaseClient.sql(
            """
            INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at)
            VALUES ('70000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001',100.0000,'MYR',100.0000,1,'manual','2026-12-20T04:00:00Z');
            UPDATE bills SET source_transaction_id='70000000-0000-0000-0000-000000000001',source_transaction_occurred_at='2026-12-20T04:00:00Z'
            WHERE id='40000000-0000-0000-0000-000000000001'
            """
        ).fetch().rowsUpdated().awaitSingle()
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Dine out"))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        val joined = groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-4")
        claim(groups.get(OWNER, created.id), BILL_1, ITEM_A)
        claim(groups.getGuest(created.shareToken, joined.memberToken), BILL_1, ITEM_B)
        suspend fun discount(amount: String, version: Long? = null) = bills.setDiscount(
            OWNER, BILL_1, SetBillDiscountRequest(amount, version ?: bills.getOwnerBill(OWNER, BILL_1).allocationVersion)
        )
        suspend fun spending() = databaseClient.sql(
            "SELECT amount_myr, personal_amount_myr FROM transaction_spending WHERE id='70000000-0000-0000-0000-000000000001'"
        ).map { row, _ ->
            row.get("amount_myr", java.math.BigDecimal::class.java)!!.toPlainString() to
                row.get("personal_amount_myr", java.math.BigDecimal::class.java)!!.toPlainString()
        }.one().awaitSingle()

        val bill = discount("25.00")
        assertThat(bill.totalAmount).isEqualTo("75.0000")
        assertThat(bill.participants.map { it.totalOwed }).containsExactlyInAnyOrder("45.0000", "30.0000")
        assertThat(bill.participants.map { it.discountShare }).containsExactlyInAnyOrder("15.0000", "10.0000")
        assertThat(groups.get(OWNER, created.id).transfers.single().amount).isEqualTo("30.0000")
        assertThat(spending()).isEqualTo("75.0000" to "45.0000")

        assertThat(discount("10.00").totalAmount).isEqualTo("90.0000") // replaces, never adds up
        assertThrows<StaleBillException> { discount("5.00", version = 1) }
        assertThrows<BillValidationException> { discount("100.00") }
        assertThrows<BillValidationException> { discount("1.005") }
        assertThrows<BillNotFoundException> { bills.setDiscount(UUID.randomUUID(), BILL_1, SetBillDiscountRequest("1", 1)) }
        assertThat(discount("0").totalAmount).isEqualTo("100.0000")
        assertThat(spending()).isEqualTo("100.0000" to "60.0000")

        // An expense you changed yourself is left alone.
        databaseClient.sql("UPDATE transactions SET amount=70,amount_myr=70").fetch().rowsUpdated().awaitSingle()
        discount("25.00")
        assertThat(spending().first).isEqualTo("70.0000")
        Unit
    }

    @Test
    fun `someone marked as paid blocks a later discount`() = runBlocking {
        val shareToken = "share-bill-3"
        val joined = bills.joinGuestBill(shareToken, JoinBillRequest("Mei"), "join-mei-1")
        val picked = bills.selectGuestItems(
            shareToken, SelectBillItemsRequest(joined.participantToken, listOf(ITEM_TEH), expectedAllocationVersion = joined.summary.allocationVersion)
        )
        val mei = bills.getOwnerBill(OWNER, BILL_3).participants.single()
        val paid = bills.markPaid(OWNER, BILL_3, MarkPaidRequest(mei.id, true, picked.allocationVersion))
        assertThrows<BillPaidAllocationConflictException> {
            bills.setDiscount(OWNER, BILL_3, SetBillDiscountRequest("1.00", paid.allocationVersion))
        }
        assertThat(bills.getOwnerBill(OWNER, BILL_3).totalAmount).isEqualTo("9.0000")
        Unit
    }

    @Test
    fun `an owner picks their own items and the paid receipt becomes one expense with only their part as spending`() = runBlocking {
        run(
            """
            INSERT INTO receipt_extractions(id,user_id,raw_ocr_text,extracted_data,confidence)
            VALUES ('80000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001','','{"date":"2026-12-20"}','high');
            UPDATE bills SET source_receipt_id='80000000-0000-0000-0000-000000000001' WHERE id='40000000-0000-0000-0000-000000000001'
            """
        )
        val friend = bills.joinGuestBill(LINK_1, JoinBillRequest("Alex"), "join-alex-5")
        val me = bills.joinAsUser(OWNER, LINK_1)
        assertThat(me.summary.displayName).isEqualTo("Group Owner")
        assertThat(me.summary.paymentQrProfile).isNull()
        assertThat(bills.joinAsUser(OWNER, LINK_1).participantToken).isEqualTo(me.participantToken)

        // One dish shared between the owner and a friend is now halved instead of charged to the friend in full.
        pick(LINK_1, friend.participantToken, ITEM_A)
        pick(LINK_1, me.participantToken, ITEM_A)
        val recorded = bills.recordShare(OWNER, LINK_1, RecordShareRequest(me.participantToken))
        assertThat(recorded.inExpenses).isTrue()
        assertThat(recorded.totalOwed).isEqualTo("30.0000")
        bills.recordShare(OWNER, LINK_1, RecordShareRequest(me.participantToken))

        // Alex owes 30; the unclaimed 40 stays the owner's until someone claims it.
        assertThat(expenses(OWNER)).containsExactly("receipt 100.0000 70.0000 2026-12-20T04:00:00Z")
        val people = bills.getOwnerBill(OWNER, BILL_1).participants
        val mine = people.single { it.isOwner }
        assertThat(mine.displayName).isEqualTo("Group Owner")
        assertThrows<BillValidationException> {
            bills.markPaid(OWNER, BILL_1, MarkPaidRequest(mine.id, true, mine.allocationVersion))
        }
        assertThat(bills.listOwnerBills(OWNER).single { it.id == BILL_1 }.participantCount).isEqualTo(1)
        Unit
    }

    @Test
    fun `a signed-in guest's share is their own expense and follows the split until they edit it`() = runBlocking {
        val anonymous = bills.joinGuestBill(LINK_3, JoinBillRequest("Mei"), "join-mei-2")
        assertThrows<BillValidationException> {
            bills.recordShare(MEI, LINK_3, RecordShareRequest(anonymous.participantToken))
        }
        pick(LINK_3, anonymous.participantToken, ITEM_TEH)
        // Mei picked before signing up; adding the share links that same place on the bill to her account.
        val recorded = bills.recordShare(MEI, LINK_3, RecordShareRequest(anonymous.participantToken))
        assertThat(recorded.inExpenses).isTrue()
        bills.recordShare(MEI, LINK_3, RecordShareRequest(anonymous.participantToken))
        assertThat(expenses(MEI).single()).startsWith("manual 9.0000 9.0000")
        assertThat(expenses(OWNER)).isEmpty()
        assertThat(bills.joinAsUser(MEI, LINK_3).participantToken).isEqualTo(anonymous.participantToken)
        assertThrows<BillValidationException> {
            bills.recordShare(OWNER, LINK_3, RecordShareRequest(anonymous.participantToken))
        }

        // Moving the expense to another day keeps it tied to the split.
        val (id, version) = databaseClient.sql("SELECT id, version FROM transactions WHERE user_id='$MEI'")
            .map { row, _ -> row.get("id", UUID::class.java)!! to row.get("version", java.lang.Long::class.java)!!.toLong() }
            .one().awaitSingle()
        transactions.updateTransaction(
            MEI, id, UpdateTransactionRequest(expectedVersion = version, occurredAt = Instant.parse("2026-12-01T04:00:00Z"))
        )
        val sharer = bills.joinGuestBill(LINK_3, JoinBillRequest("Ali"), "join-ali-1")
        pick(LINK_3, sharer.participantToken, ITEM_TEH)
        assertThat(expenses(MEI)).containsExactly("manual 4.5000 4.5000 2026-12-01T04:00:00Z")

        run("UPDATE transactions SET amount=5,amount_myr=5")
        pick(LINK_3, sharer.participantToken)
        assertThat(expenses(MEI).single()).startsWith("manual 5.0000")

        run("UPDATE transactions SET amount=9,amount_myr=9")
        pick(LINK_3, anonymous.participantToken)
        assertThat(expenses(MEI)).isEmpty()
        assertThat(bills.getGuestSummary(LINK_3, anonymous.participantToken).inExpenses).isFalse()

        pick(LINK_3, anonymous.participantToken, ITEM_TEH)
        bills.recordShare(MEI, LINK_3, RecordShareRequest(anonymous.participantToken))
        // Account deletion removes expenses first, then the user.
        run("DELETE FROM transactions WHERE user_id='$MEI'; DELETE FROM users WHERE id='$MEI'")
        val left = bills.getGuestSummary(LINK_3, anonymous.participantToken)
        assertThat(left.displayName).isEqualTo("Mei")
        assertThat(left.inExpenses).isFalse()
        pick(LINK_3, sharer.participantToken, ITEM_TEH)
        Unit
    }

    @Test
    fun `in a group the owner records the whole bill only when they paid it`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip"))
        val alex = groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-6").group.members.single { it.isViewer }
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_2, paidByMemberId = alex.id))
        val view = groups.get(OWNER, created.id)
        claim(view, BILL_1, ITEM_A)
        claim(view, BILL_2, ITEM_C)
        view.bills.forEach {
            bills.recordShare(OWNER, it.shareToken, RecordShareRequest(requireNotNull(it.viewerParticipantToken)))
        }
        assertThat(expenses(OWNER).map { it.substringBeforeLast(' ') })
            .containsExactlyInAnyOrder("manual 100.0000 100.0000", "manual 30.0000 30.0000")
        assertThrows<BillValidationException> { bills.joinAsUser(MEI, view.bills.first().shareToken) }
        Unit
    }

    @Test
    fun `signing in on a group link finds the person already there instead of adding them twice`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip", ownerDisplayName = "Jae"))
        assertThat(groups.joinAsUser(OWNER, created.shareToken).group.members.single().isOwner).isTrue()

        val mei = groups.joinAsUser(MEI, created.shareToken)
        val view = groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        assertThat(groups.joinAsUser(MEI, created.shareToken).memberToken).isEqualTo(mei.memberToken)
        val hers = groups.getGuest(created.shareToken, mei.memberToken).bills.single().viewerParticipantToken
        assertThat(bills.joinAsUser(MEI, view.bills.single().shareToken).participantToken).isEqualTo(hers)

        // Joined as a guest first, then signed in on a bill: the group knows them from then on.
        val tokens = groups.create(OWNER, CreateSplitGroupRequest(name = "Lunch")).let { lunch ->
            val guest = groups.joinGuest(lunch.shareToken, JoinBillRequest("M"), "join-m-1")
            val bill = groups.addBill(OWNER, lunch.id, AddGroupBillRequest(BILL_2)).bills.single()
            val token = requireNotNull(groups.getGuest(lunch.shareToken, guest.memberToken).bills.single().viewerParticipantToken)
            pick(bill.shareToken, token, ITEM_C)
            bills.recordShare(MEI, bill.shareToken, RecordShareRequest(token))
            guest.memberToken to groups.joinAsUser(MEI, lunch.shareToken).memberToken
        }
        assertThat(tokens.second).isEqualTo(tokens.first)
        Unit
    }

    private suspend fun run(sql: String) {
        databaseClient.sql(sql).fetch().rowsUpdated().awaitSingle()
    }

    /** "source paid personal date" per expense. */
    private suspend fun expenses(userId: UUID): List<String> = databaseClient.sql(
        """
        SELECT t.source, t.amount, s.personal_amount_myr, t.occurred_at
        FROM transactions t JOIN transaction_spending s ON s.id = t.id WHERE t.user_id = '$userId'
        """
    ).map { row, _ ->
        listOf(
            row.get(0, String::class.java), row.get(1, java.math.BigDecimal::class.java)!!.toPlainString(),
            row.get(2, java.math.BigDecimal::class.java)!!.toPlainString(), row.get(3, Instant::class.java)
        ).joinToString(" ")
    }.all().collectList().awaitSingle()

    private suspend fun pick(shareToken: String, participantToken: String, vararg items: UUID) = bills.selectGuestItems(
        shareToken,
        SelectBillItemsRequest(
            participantToken, items.toList(), expectedAllocationVersion = bills.getGuestBill(shareToken).allocationVersion
        )
    )

    private suspend fun claim(view: SplitGroupResponse, billId: UUID, itemId: UUID, quantity: String? = null): GuestBillSummaryResponse {
        val bill = view.bills.single { it.billId == billId }
        val version = bills.getGuestBill(bill.shareToken).allocationVersion
        return bills.selectGuestItems(
            bill.shareToken,
            SelectBillItemsRequest(
                requireNotNull(bill.viewerParticipantToken), listOf(itemId),
                quantities = quantity?.let { mapOf(itemId to it) }.orEmpty(),
                expectedAllocationVersion = version
            )
        )
    }

    companion object {
        private val OWNER = UUID.fromString("10000000-0000-0000-0000-000000000001")
        private val MEI = UUID.fromString("10000000-0000-0000-0000-000000000002")
        private const val LINK_1 = "share-bill-1"
        private const val LINK_3 = "share-bill-3"
        private val BILL_1 = UUID.fromString("40000000-0000-0000-0000-000000000001")
        private val BILL_2 = UUID.fromString("40000000-0000-0000-0000-000000000002")
        private val ITEM_A = UUID.fromString("50000000-0000-0000-0000-00000000000a")
        private val ITEM_B = UUID.fromString("50000000-0000-0000-0000-00000000000b")
        private val ITEM_C = UUID.fromString("50000000-0000-0000-0000-00000000000c")
        private val BILL_3 = UUID.fromString("40000000-0000-0000-0000-000000000003")
        private val ITEM_TEH = UUID.fromString("50000000-0000-0000-0000-00000000000d")

        private const val SEED_SQL = """
            INSERT INTO users(id,email,password_hash,full_name)
            VALUES ('10000000-0000-0000-0000-000000000001','groups@test.invalid','hash','Group Owner'),
                   ('10000000-0000-0000-0000-000000000002','mei@test.invalid','hash','Mei Ling');
            INSERT INTO payment_qr_profiles(id,user_id,provider,display_name)
            VALUES ('60000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001','duitnow','Owner QR');
            INSERT INTO bills(id,owner_user_id,merchant_name,share_token,subtotal,total_amount,expires_at,allocation_version,payment_qr_profile_id)
            VALUES
              ('40000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001','Lunch','share-bill-1',100.0000,100.0000,NOW() + INTERVAL '1 day',1,'60000000-0000-0000-0000-000000000001'),
              ('40000000-0000-0000-0000-000000000002','10000000-0000-0000-0000-000000000001','Grab','share-bill-2',30.0000,30.0000,NOW() + INTERVAL '1 day',1,NULL),
              ('40000000-0000-0000-0000-000000000003','10000000-0000-0000-0000-000000000001','Mamak','share-bill-3',9.0000,9.0000,NOW() + INTERVAL '1 day',1,NULL);
            INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total) VALUES
              ('50000000-0000-0000-0000-00000000000a','40000000-0000-0000-0000-000000000001','Nasi lemak',1,60.0000,60.0000),
              ('50000000-0000-0000-0000-00000000000b','40000000-0000-0000-0000-000000000001','Mee goreng',1,40.0000,40.0000),
              ('50000000-0000-0000-0000-00000000000c','40000000-0000-0000-0000-000000000002','Ride',1,30.0000,30.0000),
              ('50000000-0000-0000-0000-00000000000d','40000000-0000-0000-0000-000000000003','Teh tarik',3,3.0000,9.0000);
        """

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_split_group_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/${postgres.databaseName}"
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}
