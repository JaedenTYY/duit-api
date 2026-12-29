package com.duit.bill

import com.duit.privacy.DeletionMarkerStore
import com.duit.transaction.TransactionService
import com.duit.transaction.UpdateTransactionRequest
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import java.math.BigDecimal
import java.util.UUID
import kotlin.random.Random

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

        claim(groups.get(OWNER, created.id), BILL_3, ITEM_TEH, shares = 2)
        val alexView = groups.getGuest(created.shareToken, joined.memberToken)
        assertThrows<BillItemOverClaimedException> { claim(alexView, BILL_3, ITEM_TEH, shares = 2) }
        val alex = claim(alexView, BILL_3, ITEM_TEH)

        assertThat(alex.totalOwed).isEqualTo("3.0000")
        assertThat(alex.selectedItems.single().quantity).isEqualTo("1.0000")
        val item = bills.getGuestBill(groups.get(OWNER, created.id).bills.single().shareToken).items.single()
        assertThat(item.claimedQuantity).isEqualTo("3.0000")
        Unit
    }

    @Test
    fun `a discount lowers every share and the linked expense, and can be replaced or removed`() = runBlocking {
        recordLunchAsExpense()
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Dine out"))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        val joined = groups.joinGuest(created.shareToken, JoinBillRequest("Alex"), "join-alex-4")
        claim(groups.get(OWNER, created.id), BILL_1, ITEM_A)
        claim(groups.getGuest(created.shareToken, joined.memberToken), BILL_1, ITEM_B)
        suspend fun discount(amount: String) = bills.setDiscount(OWNER, BILL_1, SetBillDiscountRequest(amount))

        val bill = discount("25.00")
        assertThat(bill.totalAmount).isEqualTo("75.0000")
        assertThat(bill.participants.map { it.totalOwed }).containsExactlyInAnyOrder("45.0000", "30.0000")
        assertThat(bill.participants.map { it.discountShare }).containsExactlyInAnyOrder("15.0000", "10.0000")
        assertThat(groups.get(OWNER, created.id).transfers.single().amount).isEqualTo("30.0000")
        assertThat(spending()).isEqualTo("75.0000" to "45.0000")

        assertThat(discount("10.00").totalAmount).isEqualTo("90.0000") // replaces, never adds up
        assertThrows<BillValidationException> { discount("100.00") }
        assertThrows<BillValidationException> { discount("1.005") }
        assertThrows<BillNotFoundException> { bills.setDiscount(UUID.randomUUID(), BILL_1, SetBillDiscountRequest("1")) }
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
        pick(shareToken, joined.participantToken, ITEM_TEH)
        markPaid(BILL_3, person(BILL_3, "Mei").id)
        assertThrows<BillPaidAllocationConflictException> { bills.setDiscount(OWNER, BILL_3, SetBillDiscountRequest("1.00")) }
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
            bills.markPaid(OWNER, BILL_1, MarkPaidRequest(mine.id, true, mine.totalOwed))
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
        pick(LINK_3, anonymous.participantToken, ITEM_TEH, shares = 3)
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
        pick(LINK_3, anonymous.participantToken, ITEM_TEH, shares = 2)
        assertThat(expenses(MEI)).containsExactly("manual 6.0000 6.0000 2026-12-01T04:00:00Z")

        run("UPDATE transactions SET amount=5,amount_myr=5")
        pick(LINK_3, anonymous.participantToken, ITEM_TEH)
        assertThat(expenses(MEI).single()).startsWith("manual 5.0000")

        run("UPDATE transactions SET amount=3,amount_myr=3")
        pick(LINK_3, anonymous.participantToken, ITEM_TEH, shares = 0)
        assertThat(expenses(MEI)).isEmpty()
        assertThat(bills.getGuestSummary(LINK_3, anonymous.participantToken).inExpenses).isFalse()

        pick(LINK_3, anonymous.participantToken, ITEM_TEH)
        bills.recordShare(MEI, LINK_3, RecordShareRequest(anonymous.participantToken))
        // Account deletion removes expenses first, then the user.
        run("DELETE FROM transactions WHERE user_id='$MEI'; DELETE FROM users WHERE id='$MEI'")
        val left = bills.getGuestSummary(LINK_3, anonymous.participantToken)
        assertThat(left.displayName).isEqualTo("Mei")
        assertThat(left.inExpenses).isFalse()
        pick(LINK_3, anonymous.participantToken, ITEM_TEH, shares = 2)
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
    fun `a payment is taken off once, can be undone, and works after the group closes`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip", memberNames = listOf("Ben")))
        val (owner, ben) = created.members.map { it.id }
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, shares = mapOf(person(BILL_1, "Ben").id to 1)))
        groups.setOpen(OWNER, created.id, open = false)
        suspend fun pay(amount: String) = groups.recordPayment(OWNER, created.id, RecordGroupPaymentRequest(ben, owner, amount))

        assertThrows<StaleBillException> { pay("59.99") }
        val results = coroutineScope { List(4) { async(Dispatchers.IO) { runCatching { pay("60.00") } } }.awaitAll() }
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        val paid = groups.get(OWNER, created.id)
        assertThat(paid.transfers).isEmpty()
        assertThat(paid.balances.map { it.net }).containsOnly("0.0000")
        assertThat(paid.payments.single().let { Triple(it.fromMemberId, it.toMemberId, it.amount) }).isEqualTo(Triple(ben, owner, "60.0000"))

        // Someone who took part in a payment stays in the group, and only the owner can undo it.
        groups.setOpen(OWNER, created.id, open = true)
        groups.setPayer(OWNER, created.id, BILL_1, SetGroupBillPayerRequest(owner))
        assertThrows<BillValidationException> { groups.removeNamedMember(OWNER, created.id, ben) }
        assertThrows<BillNotFoundException> { groups.undoPayment(MEI, created.id, paid.payments.single().id) }
        val undone = groups.undoPayment(OWNER, created.id, paid.payments.single().id)
        assertThat(undone.payments).isEmpty()
        assertThat(undone.transfers.single().amount).isEqualTo("60.0000")

        // Deleting the account takes the group and its payments with it.
        pay("60.00")
        run("DELETE FROM users WHERE id='$OWNER'")
        assertThat(count("split_group_payments")).isZero()
        Unit
    }

    @Test
    fun `one tap puts every share not yet recorded into expenses, even after the group closes`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip", memberNames = listOf("Ben")))
        val (owner, ben) = created.members.map { it.id }
        // RM 9 as three teh for the owner, RM 30 ride paid by Ben, and a lunch the owner had nothing from.
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_3))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_2, paidByMemberId = ben))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1, paidByMemberId = ben))
        val view = groups.get(OWNER, created.id)
        assertThat(view.viewerUnrecordedShare).isEqualTo("0.0000")
        claim(view, BILL_3, ITEM_TEH, shares = 3)
        claim(view, BILL_2, ITEM_C)
        assertThat(groups.setOpen(OWNER, created.id, open = false).viewerUnrecordedShare).isEqualTo("39.0000")

        repeat(2) {
            assertThat(groups.recordShares(OWNER, created.shareToken, RecordGroupSharesRequest()).viewerUnrecordedShare).isEqualTo("0.0000")
        }
        assertThat(expenses(OWNER).map { it.substringBeforeLast(' ') })
            .containsExactlyInAnyOrder("manual 9.0000 9.0000", "manual 30.0000 30.0000")
        assertThrows<ParticipantNotFoundException> { groups.recordShares(MEI, created.shareToken, RecordGroupSharesRequest()) }
        assertThat(owner).isNotEqualTo(ben)
        Unit
    }

    @Test
    fun `a member's share leaves out the rounding they collect, so it matches their spending`() = runBlocking {
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip", memberNames = listOf("Ben", "Siti")))
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, lineTotal = "10.00", shares = bill(BILL_1).participants.associate { it.id to 1 }))
        edit(BILL_1, UpdateBillItemRequest(ITEM_B, lineTotal = "0.00"))
        val view = groups.get(OWNER, created.id)
        val mine = view.balances.single { balance -> view.members.single { it.isOwner }.id == balance.memberId }
        assertThat(Triple(mine.paid, mine.owed, mine.net)).isEqualTo(Triple("10.0000", "3.3000", "6.7000"))
        assertThat(view.viewerUnrecordedShare).isEqualTo("3.3000")
        groups.recordShares(OWNER, created.shareToken, RecordGroupSharesRequest())
        assertThat(expenses(OWNER).single()).startsWith("manual 10.0000 3.3000")
        Unit
    }

    @Test
    fun `a reviewed receipt is saved with its group in one step, or not at all`() = runBlocking {
        val receipt = UUID.randomUUID()
        run("INSERT INTO receipt_extractions(id,user_id,raw_ocr_text,extracted_data,confidence) VALUES ('$receipt','$OWNER','','{}','high')")
        fun request(groupId: UUID, currency: String = "MYR") = ReviewedBillRequest(
            receipt, "Kopitiam", currency, "10.00", "0", "0", "10.00", listOf(ReviewedBillItem("Laksa", "1", "10.00")), groupId
        )
        val created = groups.create(OWNER, CreateSplitGroupRequest(name = "Trip", memberNames = listOf("Ben")))
        val before = count("bills")
        assertThrows<BillValidationException> { groups.createBill(OWNER, created.id, request(created.id, "THB")) }
        assertThrows<BillNotFoundException> { groups.createBill(MEI, created.id, request(created.id)) }
        assertThat(count("bills")).isEqualTo(before)

        val saved = List(2) { groups.createBill(OWNER, created.id, request(created.id)) }
        assertThat(saved.map { it.id }.toSet()).hasSize(1)
        assertThat(saved.first().groupId).isEqualTo(created.id)
        assertThat(saved.first().participants).hasSize(2)
        assertThat(count("bills")).isEqualTo(before + 1)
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

    @Test
    fun `the owner says how many share an item, and a friend takes one share with one tap`() = runBlocking {
        val mei = bills.joinGuestBill(LINK_1, JoinBillRequest("Mei"), "join-mei-7").participantToken
        val ben = addPerson(BILL_1, "Ben")
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, shareCount = 3, shares = mapOf(ben to 1)))

        assertThat(pick(LINK_1, mei, ITEM_A).totalOwed).isEqualTo("20.0000")
        assertThat(pick(LINK_1, mei, ITEM_A, shares = 2).totalOwed).isEqualTo("40.0000")
        val item = bills.getGuestBill(LINK_1).items.single { it.id == ITEM_A }
        assertThat(item.shareCount to item.claimedQuantity).isEqualTo(3 to "3.0000")

        // Fewer shares than people already have is refused, and nothing else in that save is kept.
        assertThrows<BillItemOverClaimedException> {
            edit(BILL_1, UpdateBillItemRequest(ITEM_B, name = "Changed"), UpdateBillItemRequest(ITEM_A, shareCount = 2))
        }
        for (shares in listOf(mapOf(UUID.randomUUID() to 1), mapOf(ben to -1))) {
            assertThrows<BillValidationException> { edit(BILL_1, UpdateBillItemRequest(ITEM_A, shares = shares)) }
        }
        assertThrows<BillValidationException> { edit(BILL_1, UpdateBillItemRequest(ITEM_C, shareCount = 2)) }
        assertThrows<BillNotFoundException> {
            bills.updateItems(MEI, BILL_1, UpdateBillItemsRequest(listOf(UpdateBillItemRequest(ITEM_A, shareCount = 4))))
        }
        // Both lines were saved in the same instant, and an edit must not make them swap places.
        assertThat(bill(BILL_1).items.map { it.name }).containsExactly("Nasi lemak", "Mee goreng")

        // The owner can move shares between people: none for Ben, all three for Mei.
        val moved = edit(BILL_1, UpdateBillItemRequest(ITEM_A, shares = mapOf(ben to 0, person(BILL_1, "Mei").id to 3)))
        assertThat(moved.participants.associate { it.displayName to it.totalOwed }).isEqualTo(mapOf("Mei" to "60.0000", "Ben" to "0.0000"))
        Unit
    }

    @Test
    fun `a friend splits a dish they had, but never takes a friend's share or changes what someone paid`() = runBlocking {
        val (mei, ben) = listOf("Mei", "Ben").map { bills.joinGuestBill(LINK_1, JoinBillRequest(it), "join-$it-split").participantToken }
        suspend fun split(token: String, ways: Int, shares: Int = 1) =
            bills.pickItem(LINK_1, PickBillItemRequest(token, ITEM_A, shares, shareCount = ways))
        suspend fun ways() = bills.getGuestBill(LINK_1).items.single { it.id == ITEM_A }.shareCount

        assertThrows<BillValidationException> { split(mei, 3, shares = 0) }
        assertThat(split(mei, 3).totalOwed).isEqualTo("20.0000")
        assertThat(ways()).isEqualTo(3)
        // The same tap sent twice changes nothing.
        val version = bills.getGuestBill(LINK_1).allocationVersion
        assertThat(split(mei, 3).bill.allocationVersion).isEqualTo(version)

        assertThat(pick(LINK_1, ben, ITEM_A, shares = 2).totalOwed).isEqualTo("40.0000")
        for (tooFew in 1..2) assertThrows<BillItemOverClaimedException> { split(mei, tooFew) }
        assertThat(ways()).isEqualTo(3)
        assertThat(bills.getGuestPicks(LINK_1, ben).totalOwed).isEqualTo("40.0000")

        // One way is just the dish again.
        pick(LINK_1, ben, ITEM_A, shares = 0)
        assertThat(split(mei, 1).totalOwed).isEqualTo("60.0000")
        assertThat(ways()).isNull()

        split(mei, 2)
        pick(LINK_1, ben, ITEM_A)
        markPaid(BILL_1, person(BILL_1, "Ben").id)
        assertThrows<BillPaidAllocationConflictException> { split(mei, 3) }
        assertThrows<BillPaidAllocationConflictException> { split(ben, 3) }
        assertThat(bill(BILL_1).participants.map { it.totalOwed }).containsExactly("30.0000", "30.0000")
        Unit
    }

    @Test
    fun `people already sharing a dish equally have one share each once the owner sets how many there are`() = runBlocking {
        for (name in listOf("Ali", "Siti")) {
            pick(LINK_1, bills.joinGuestBill(LINK_1, JoinBillRequest(name), "join-$name-8").participantToken, ITEM_A)
        }
        assertThat(bill(BILL_1).participants.map { it.totalOwed }).containsExactly("30.0000", "30.0000")

        val edited = edit(BILL_1, UpdateBillItemRequest(ITEM_A, shareCount = 3))
        assertThat(edited.participants.map { it.totalOwed }).containsExactly("20.0000", "20.0000")
        assertThat(edited.unallocatedTotal).isEqualTo("60.0000") // one share of the nasi lemak, and the mee goreng
        Unit
    }

    @Test
    fun `a new price moves the total and the recorded expense, unless the lines never added up`() = runBlocking {
        recordLunchAsExpense()
        val dearer = edit(BILL_1, UpdateBillItemRequest(ITEM_A, name = " Nasi lemak ayam ", lineTotal = "72.50"))
        assertThat(listOf(dearer.subtotal, dearer.totalAmount)).containsExactly("112.5000", "112.5000")
        val item = dearer.items.single { it.id == ITEM_A }
        assertThat(listOf(item.name, item.unitPrice, item.lineTotal)).containsExactly("Nasi lemak ayam", "72.5000", "72.5000")
        assertThat(spending().first).isEqualTo("112.5000")
        assertThrows<BillValidationException> { edit(BILL_1, UpdateBillItemRequest(ITEM_A, lineTotal = "72.505")) }
        assertThrows<BillValidationException> { edit(BILL_1, UpdateBillItemRequest(ITEM_A, name = "  ")) }

        // The scan read RM 30 where the receipt says RM 40. Putting that right does not change what was paid.
        run("UPDATE bill_items SET unit_price=30,line_total=30 WHERE id='$ITEM_B'")
        val fixed = edit(BILL_1, UpdateBillItemRequest(ITEM_B, lineTotal = "40.00"))
        assertThat(listOf(fixed.totalAmount, fixed.lineAdjustment)).containsExactly("112.5000", "0.0000")
        assertThat(spending().first).isEqualTo("112.5000")
        Unit
    }

    @Test
    fun `someone added by name can be picked for, marked as paid, and taken off while they have not paid`() = runBlocking {
        val ben = addPerson(BILL_3, " Ben ")
        edit(BILL_3, UpdateBillItemRequest(ITEM_TEH, shares = mapOf(ben to 2)))
        val added = person(BILL_3, "Ben")
        assertThat(added.totalOwed).isEqualTo("6.0000")
        assertThat(added.removable to added.onDuit).isEqualTo(true to false)

        markPaid(BILL_3, ben)
        assertThrows<BillPaidAllocationConflictException> { removePerson(BILL_3, ben) }
        // What someone already paid cannot change behind their back.
        assertThrows<BillPaidAllocationConflictException> { edit(BILL_3, UpdateBillItemRequest(ITEM_TEH, lineTotal = "12.00")) }
        markPaid(BILL_3, ben, isPaid = false)
        val emptied = removePerson(BILL_3, ben)
        assertThat(emptied.participants).isEmpty()
        assertThat(emptied.unallocatedTotal).isEqualTo("9.0000")

        bills.joinGuestBill(LINK_3, JoinBillRequest("Mei"), "join-mei-8")
        assertThat(person(BILL_3, "Mei").removable).isFalse()
        assertThrows<BillValidationException> { removePerson(BILL_3, person(BILL_3, "Mei").id) }
        assertThrows<BillValidationException> { addPerson(BILL_3, "   ") }
        Unit
    }

    @Test
    fun `when a friend paid, their saved QR replaces the owner's only after they say yes`() = runBlocking {
        run("UPDATE payment_qr_profiles SET is_default=true")
        recordLunchAsExpense()
        val me = bills.joinAsUser(OWNER, LINK_1).participantToken
        val mei = bills.joinAsUser(MEI, LINK_1).participantToken
        val ben = bills.joinGuestBill(LINK_1, JoinBillRequest("Ben"), "join-ben-1").participantToken
        pick(LINK_1, me, ITEM_A)
        pick(LINK_1, ben, ITEM_B)
        assertThat(bills.getGuestSummary(LINK_1, ben).paymentQrProfile?.displayName).isEqualTo("Owner QR")
        assertThat(spending()).isEqualTo("100.0000" to "60.0000")

        val meiId = person(BILL_1, "Mei Ling").id
        val before = bill(BILL_1).allocationVersion
        val asked = bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(meiId))
        assertThat(asked.allocationVersion).isEqualTo(before)
        assertThat(asked.payer).isEqualTo(BillPayerResponse(meiId, "Mei Ling", PayerQrStatus.waiting, null))
        assertThat(asked.paymentQrProfile).isNull()
        // The owner did not pay, so only their own part left their pocket.
        assertThat(spending()).isEqualTo("60.0000" to "60.0000")

        // Nobody can answer for her, and she needs a saved QR to say yes.
        suspend fun answer(user: UUID, token: String, show: Boolean) = bills.answerPayerQr(user, LINK_1, PayerQrRequest(token, show))
        assertThrows<BillValidationException> { answer(OWNER, me, true) }
        assertThrows<BillValidationException> { answer(OWNER, mei, true) }
        assertThrows<PaymentQrProfileNotFoundException> { answer(MEI, mei, true) }
        run("INSERT INTO payment_qr_profiles(user_id,provider,display_name,is_default) VALUES ('$MEI','duitnow','Mei QR',true)")
        assertThat(bill(BILL_1).payer?.qrStatus).isEqualTo(PayerQrStatus.waiting)
        assertThat(bills.getGuestSummary(LINK_1, ben).paymentQrProfile).isNull()

        val yes = answer(MEI, mei, true)
        assertThat(yes.paymentQrProfile).isNull()
        assertThat(yes.payer).isEqualTo(
            GuestBillPayerResponse(
                "Mei Ling", isYou = true, PayerQrStatus.shown,
                listOf(GuestBillOwedResponse("Group Owner", "60.0000", false), GuestBillOwedResponse("Ben", "40.0000", false))
            )
        )
        val bens = bills.getGuestSummary(LINK_1, ben)
        assertThat(bens.paymentQrProfile?.displayName).isEqualTo("Mei QR")
        assertThat(bens.payer).isEqualTo(GuestBillPayerResponse("Mei Ling", isYou = false))
        assertThat(bill(BILL_1).payer?.paymentQrProfile?.displayName).isEqualTo("Mei QR")
        // Someone who has the link but has not joined sees neither.
        assertThat(bills.getGuestBill(LINK_1).paymentQrProfile).isNull()

        assertThat(answer(MEI, mei, false).payer?.qrStatus).isEqualTo(PayerQrStatus.declined)
        assertThat(bills.getGuestSummary(LINK_1, ben).paymentQrProfile).isNull()
        assertThrows<BillValidationException> { bills.setPaymentQrProfile(OWNER, BILL_1, BillPaymentQrProfileRequest(null)) }

        // Changing who paid forgets the answer: the next payer is asked again.
        val back = bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(person(BILL_1, "Group Owner").id))
        assertThat(back.payer).isNull()
        assertThat(back.paymentQrProfile?.displayName).isEqualTo("Owner QR")
        assertThat(bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(meiId)).payer?.qrStatus).isEqualTo(PayerQrStatus.waiting)

        // Deleting her account leaves her name on the bill and nothing else.
        run("DELETE FROM users WHERE id='$MEI'")
        assertThat(bill(BILL_1).payer).isEqualTo(BillPayerResponse(meiId, "Mei Ling", PayerQrStatus.no_account, null))
        Unit
    }

    @Test
    fun `when a friend paid, the owner owes too, and the payer cannot change once someone has paid them`() = runBlocking {
        val me = bills.joinAsUser(OWNER, LINK_3).participantToken
        pick(LINK_3, me, ITEM_TEH, shares = 3)
        val ben = addPerson(BILL_3, "Ben")
        val mine = person(BILL_3, "Group Owner").id
        assertThrows<BillValidationException> { markPaid(BILL_3, mine) }

        bills.setPayer(OWNER, BILL_3, SetBillPayerRequest(ben))
        assertThat(bill(BILL_3).payer?.qrStatus).isEqualTo(PayerQrStatus.no_account)
        assertThrows<BillValidationException> { markPaid(BILL_3, ben) }
        assertThrows<BillValidationException> { removePerson(BILL_3, ben) }
        // Only the owner's own part is their expense, not the whole bill.
        assertThat(bill(BILL_3).inExpenses).isFalse()
        bills.recordShare(OWNER, LINK_3, RecordShareRequest(me))
        assertThat(expenses(OWNER).single()).startsWith("manual 9.0000 9.0000")
        assertThat(bill(BILL_3).inExpenses).isTrue()

        markPaid(BILL_3, mine)
        val history = bills.listOwnerBills(OWNER).single { it.id == BILL_3 }
        assertThat(history.participantCount to history.paidCount).isEqualTo(1 to 1)
        assertThrows<BillPaidAllocationConflictException> { bills.setPayer(OWNER, BILL_3, SetBillPayerRequest()) }
        markPaid(BILL_3, mine, isPaid = false)
        assertThat(bills.setPayer(OWNER, BILL_3, SetBillPayerRequest()).payer).isNull()
        assertThrows<ParticipantNotFoundException> { bills.setPayer(OWNER, BILL_3, SetBillPayerRequest(UUID.randomUUID())) }
        assertThrows<BillNotFoundException> { bills.setPayer(MEI, BILL_3, SetBillPayerRequest(ben)) }
        Unit
    }

    @Test
    fun `an expired link stops friends, but owners still pick and record their own share`() = runBlocking {
        run("UPDATE bills SET expires_at=NOW() - INTERVAL '1 day' WHERE id='$BILL_3'")
        assertThrows<BillExpiredException> { bills.joinAsUser(MEI, LINK_3) }

        val me = bills.joinAsUser(OWNER, LINK_3).participantToken
        edit(BILL_3, UpdateBillItemRequest(ITEM_TEH, shares = mapOf(person(BILL_3, "Group Owner").id to 1)))
        assertThat(bill(BILL_3).inExpenses).isFalse()
        bills.recordShare(OWNER, LINK_3, RecordShareRequest(me))
        assertThat(bill(BILL_3).inExpenses).isTrue()
        assertThat(expenses(OWNER).single()).startsWith("manual 9.0000 9.0000")

        run("UPDATE bills SET status='closed' WHERE id='$BILL_3'")
        assertThrows<BillClosedException> { bills.joinAsUser(OWNER, LINK_3) }
        Unit
    }

    @Test
    fun `a group has one currency with its exchange rate, and people added by name`() = runBlocking {
        val created = groups.create(
            OWNER, CreateSplitGroupRequest(name = "Bangkok", currency = "thb", fxRate = "0.13", memberNames = listOf("Ben", " Siti "))
        )
        assertThat(created.currency to created.fxRate).isEqualTo("THB" to "0.130000")
        assertThat(created.members.associate { it.displayName to it.removable })
            .isEqualTo(mapOf("Owner" to false, "Ben" to true, "Siti" to true))
        val (ben, siti) = listOf("Ben", "Siti").map { name -> created.members.single { it.displayName == name }.id }

        // Ringgit needs no rate, and a ringgit receipt does not fit in a baht group.
        assertThat(groups.update(OWNER, created.id, UpdateSplitGroupRequest("MYR", "0.13")).fxRate).isNull()
        groups.update(OWNER, created.id, UpdateSplitGroupRequest("THB", "0.14"))
        assertThrows<BillValidationException> { groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1)) }
        run("UPDATE bills SET currency='THB'")
        groups.addBill(OWNER, created.id, AddGroupBillRequest(BILL_1))
        assertThrows<BillValidationException> { groups.update(OWNER, created.id, UpdateSplitGroupRequest("SGD", "3.4")) }
        assertThat(groups.update(OWNER, created.id, UpdateSplitGroupRequest("THB", "0.135")).fxRate).isEqualTo("0.135000")
        val mine = requireNotNull(groups.get(OWNER, created.id).bills.single().viewerParticipantToken)
        assertThat(bills.getGuestSummary(LINK_1, mine).fxRate).isEqualTo("0.135000")
        assertThat(bill(BILL_1).groupId).isEqualTo(created.id)

        // Taking Ben out frees what he had.
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, shares = mapOf(person(BILL_1, "Ben").id to 1)))
        assertThat(groups.get(OWNER, created.id).unclaimedTotal).isEqualTo("40.0000")
        assertThat(bill(BILL_1).participants.map { it.displayName }).containsExactly("Owner", "Ben", "Siti")
        edit(BILL_1, UpdateBillItemRequest(ITEM_B, shares = mapOf(person(BILL_1, "Ben").id to 1)))
        // Saved again after the second item, and still listed in the receipt's order.
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, name = "Nasi lemak ayam", shares = mapOf(person(BILL_1, "Ben").id to 1)))
        assertThat(person(BILL_1, "Ben").selectedItems.map { it.itemName }).containsExactly("Nasi lemak ayam", "Mee goreng")
        val without = groups.removeNamedMember(OWNER, created.id, ben)
        assertThat(without.members.map { it.displayName }).containsExactlyInAnyOrder("Owner", "Siti")
        assertThat(without.unclaimedTotal).isEqualTo("100.0000")

        // Not someone who paid, and not someone who joined on their own phone.
        groups.setPayer(OWNER, created.id, BILL_1, SetGroupBillPayerRequest(siti))
        val guest = groups.joinGuest(created.shareToken, JoinBillRequest("Mei"), "join-mei-9").group.members.single { it.isViewer }.id
        for (member in listOf(siti, guest)) {
            assertThrows<BillValidationException> { groups.removeNamedMember(OWNER, created.id, member) }
        }
        assertThat(groups.addNamedMember(OWNER, created.id, AddSplitGroupMemberRequest("Ali")).members).hasSize(4)
        assertThat(person(BILL_1, "Ali").totalOwed).isEqualTo("0.0000")

        // People and the payer of a group's receipt are set on the group.
        assertThrows<BillValidationException> { addPerson(BILL_1, "Zul") }
        assertThrows<BillValidationException> { bills.setPayer(OWNER, BILL_1, SetBillPayerRequest()) }
        assertThrows<BillNotFoundException> { groups.addNamedMember(MEI, created.id, AddSplitGroupMemberRequest("Zul")) }
        groups.setOpen(OWNER, created.id, open = false)
        assertThrows<BillClosedException> { groups.addNamedMember(OWNER, created.id, AddSplitGroupMemberRequest("Zul")) }
        assertThrows<BillClosedException> { groups.update(OWNER, created.id, UpdateSplitGroupRequest("THB")) }
        Unit
    }

    @Test
    fun `fourteen people tapping at the same moment all keep what they tapped`() = runBlocking {
        // The dinner that froze: 14 phones, dishes to share and drinks to count, and two people who already paid.
        run("DELETE FROM bill_items WHERE bill_id='$BILL_1'")
        run(
            """
            INSERT INTO bill_items(bill_id,name,quantity,unit_price,line_total,created_at)
            SELECT '$BILL_1', 'Dish ' || n, CASE WHEN n > 8 THEN 20 ELSE 1 END, 8.3300, CASE WHEN n > 8 THEN 20 ELSE 1 END * 8.3300,
                   NOW() + n * INTERVAL '1 second'
            FROM generate_series(1, 10) AS n;
            UPDATE bills SET subtotal=399.8400, tax_amount=23.9900, service_charge=39.9800, total_amount=463.8100 WHERE id='$BILL_1'
            """
        )
        val items = bill(BILL_1).items.map { it.id }
        val phones = List(14) { bills.joinGuestBill(LINK_1, JoinBillRequest("Friend $it"), "join-friend-$it").participantToken }
        for (early in 0..1) {
            pick(LINK_1, phones[early], items[early])
            pick(LINK_1, phones[early], items[9], shares = 1 + early)
        }
        val paid = listOf("Friend 0", "Friend 1").map { person(BILL_1, it) }.map { markPaid(BILL_1, it.id) }

        val started = System.nanoTime()
        val tapped = coroutineScope {
            phones.withIndex().drop(2).map { (person, phone) ->
                async(Dispatchers.Default) {
                    val random = Random(person)
                    val mine = mutableMapOf<UUID, Int>()
                    var last: GuestPicksResponse? = null
                    repeat(20) {
                        // The first two dishes are paid for in full; the drinks have a share for everyone.
                        val item = items.drop(2).random(random)
                        val shares = if (item in mine) 0 else 1
                        last = pick(LINK_1, phone, item, shares)
                        if (shares == 0) mine -= item else mine[item] = shares
                        assertThat(last!!.selectedItems.map { it.itemId }).containsExactlyInAnyOrderElementsOf(mine.keys)
                    }
                    "Friend $person" to mine.keys.toSet()
                }
            }.awaitAll().toMap()
        }
        println("240 taps from 12 phones took ${(System.nanoTime() - started) / 1_000_000} ms")

        val after = bill(BILL_1)
        for ((name, picks) in tapped) {
            assertThat(after.participants.single { it.displayName == name }.selectedItems.map { it.itemId }).isEqualTo(items.filter(picks::contains))
        }
        assertThat(paid.map { before -> after.participants.single { it.id == before.id }.totalOwed }).isEqualTo(paid.map { it.paidAmount })
        val exact = databaseClient.sql("SELECT sum(total_owed - rounding) AS exact FROM bill_participants WHERE bill_id='$BILL_1'")
            .map { row -> row.get("exact", BigDecimal::class.java)!! }.one().awaitSingle()
        assertThat(exact + after.unallocatedTotal.toBigDecimal()).isEqualByComparingTo("463.81")
        // 14 joined, 4 early picks and 2 marked as paid, then every one of the 240 taps was saved.
        assertThat(after.allocationVersion).isEqualTo(1L + 14 + 4 + 2 + 240)
        Unit
    }

    @Test
    fun `when everyone wants the last share, exactly one person gets it`() = runBlocking {
        val phones = List(14) { bills.joinGuestBill(LINK_3, JoinBillRequest("Friend $it"), "join-last-$it").participantToken }
        pick(LINK_3, phones[0], ITEM_TEH, shares = 2)
        assertThat(bills.getGuestBill(LINK_3).items.single().taken).isFalse()

        val results = coroutineScope {
            phones.drop(1).map { async(Dispatchers.Default) { runCatching { pick(LINK_3, it, ITEM_TEH) } } }.awaitAll()
        }

        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.mapNotNull { it.exceptionOrNull() }).hasSize(12).allMatch { it is BillItemOverClaimedException }
        val winner = phones.drop(1)[results.indexOfFirst { it.isSuccess }]
        assertThat(bills.getGuestPicks(LINK_3, winner).totalOwed).isEqualTo("3.0000")
        assertThat(bills.getGuestPicks(LINK_3, winner).bill.items.single().taken).isTrue()
        // Someone who puts theirs back makes room again.
        pick(LINK_3, phones[0], ITEM_TEH)
        assertThat(bills.getGuestBill(LINK_3).items.single().taken).isFalse()
        Unit
    }

    @Test
    fun `the owner taps who had an item, one more person fits on a full one, and the same tap again undoes it`() = runBlocking {
        val (ali, ben, siti) = listOf("Ali", "Ben", "Siti").map { addPerson(BILL_1, it) }
        suspend fun tap(person: UUID, shares: Int, item: UUID = ITEM_A) =
            edit(BILL_1, UpdateBillItemRequest(item, shares = mapOf(person to shares))).let { bill ->
                bill.items.single { it.id == item }.shareCount to bill.participants.map { it.totalOwed.dropLast(2) }
            }

        // A dish is shared equally by whoever is on it.
        assertThat(tap(ali, 1)).isEqualTo(null to listOf("60.00", "0.00", "0.00"))
        assertThat(tap(ben, 1)).isEqualTo(null to listOf("30.00", "30.00", "0.00"))
        // Two for Ben splits it into three; one again splits it into two, and it is back to sharing equally.
        assertThat(tap(ben, 2)).isEqualTo(3 to listOf("20.00", "40.00", "0.00"))
        assertThat(tap(siti, 1)).isEqualTo(4 to listOf("15.00", "30.00", "15.00"))
        assertThat(tap(siti, 0)).isEqualTo(3 to listOf("20.00", "40.00", "0.00"))
        assertThat(tap(ben, 0)).isEqualTo(null to listOf("60.00", "0.00", "0.00"))
        assertThat(tap(ben, 1)).isEqualTo(null to listOf("30.00", "30.00", "0.00"))

        // A number the owner set stays while there is room on the line.
        edit(BILL_1, UpdateBillItemRequest(ITEM_B, shareCount = 4))
        assertThat(tap(ali, 1, ITEM_B).first).isEqualTo(4)
        assertThat(tap(ali, 0, ITEM_B).first).isEqualTo(4)

        // Once Ali has paid for half a dish it stays half: nobody can be added, and Ben leaving does not give it all to Ali.
        edit(BILL_1, UpdateBillItemRequest(ITEM_A, shareCount = 2))
        markPaid(BILL_1, ali)
        assertThrows<BillPaidAllocationConflictException> { tap(siti, 1) }
        assertThrows<BillPaidAllocationConflictException> { tap(ali, 0) }
        assertThat(tap(ben, 0)).isEqualTo(2 to listOf("30.00", "0.00", "0.00"))
        assertThat(tap(siti, 1)).isEqualTo(2 to listOf("30.00", "0.00", "30.00"))
        // Everyone else can still be given other dishes.
        assertThat(tap(ben, 1, ITEM_B).second).isEqualTo(listOf("30.00", "10.00", "30.00"))
        Unit
    }

    @Test
    fun `an item can be added or removed, and the total and the recorded expense follow`() = runBlocking {
        recordLunchAsExpense()
        val ben = addPerson(BILL_1, "Ben")
        edit(BILL_1, UpdateBillItemRequest(ITEM_B, shares = mapOf(ben to 1)))

        val more = bills.addItem(OWNER, BILL_1, AddBillItemRequest(" Teh ais ", "4.50"))
        assertThat(more.items.map { it.name }).containsExactly("Nasi lemak", "Mee goreng", "Teh ais")
        assertThat(listOf(more.subtotal, more.totalAmount, more.unallocatedTotal)).containsExactly("104.5000", "104.5000", "64.5000")
        assertThat(spending().first).isEqualTo("104.5000")

        // Ben's dish goes, and so does what he owed for it.
        val fewer = bills.removeItem(OWNER, BILL_1, ITEM_B)
        assertThat(fewer.items.map { it.name }).containsExactly("Nasi lemak", "Teh ais")
        assertThat(fewer.totalAmount to fewer.participants.single().totalOwed).isEqualTo("64.5000" to "0.0000")
        assertThat(spending().first).isEqualTo("64.5000")

        edit(BILL_1, UpdateBillItemRequest(ITEM_A, shares = mapOf(ben to 1)))
        markPaid(BILL_1, ben)
        assertThrows<BillPaidAllocationConflictException> { bills.removeItem(OWNER, BILL_1, ITEM_A) }
        val last = bills.removeItem(OWNER, BILL_1, fewer.items.last().id)
        assertThat(last.participants.single().totalOwed).isEqualTo("60.0000")
        assertThrows<BillValidationException> { bills.removeItem(OWNER, BILL_1, ITEM_A) } // the only one left
        assertThrows<BillValidationException> { bills.removeItem(OWNER, BILL_1, ITEM_C) } // on another bill
        assertThrows<BillNotFoundException> { bills.addItem(MEI, BILL_1, AddBillItemRequest("Tea", "1.00")) }
        Unit
    }

    @Test
    fun `the QR of a payer without an account is for one split, and ends with it`() = runBlocking {
        run("UPDATE payment_qr_profiles SET is_default=true")
        val picture = "data:image/png;base64,QUJD"
        suspend fun add(qr: String?, user: UUID = OWNER) = bills.setPayerQr(user, BILL_1, SetPayerQrRequest(qr))
        val ben = bills.joinGuestBill(LINK_1, JoinBillRequest("Ben"), "join-ben-qr").participantToken
        val siti = bills.joinGuestBill(LINK_1, JoinBillRequest("Siti"), "join-siti-qr").participantToken
        val bensId = person(BILL_1, "Ben").id
        assertThrows<BillValidationException> { add(picture) } // the owner paid, with their own QR
        bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(bensId))
        assertThrows<BillNotFoundException> { add(picture, MEI) }

        val payer = requireNotNull(add(picture).payer)
        assertThat(payer.qrStatus to payer.paymentQrProfile?.qrImageUrl).isEqualTo(PayerQrStatus.shown to picture)
        assertThat(bills.getGuestSummary(LINK_1, siti).paymentQrProfile?.displayName).isEqualTo("Ben")
        assertThat(bills.getGuestSummary(LINK_1, ben).paymentQrProfile).isNull()
        assertThat(bills.getGuestBill(LINK_1).paymentQrProfile).isNull() // has the link, has not joined
        assertThat(add(null).payer?.qrStatus).isEqualTo(PayerQrStatus.no_account)

        // Another payer never gets Ben's QR.
        add(picture)
        bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(person(BILL_1, "Siti").id))
        assertThat(bill(BILL_1).payer?.paymentQrProfile).isNull()
        bills.setPayer(OWNER, BILL_1, SetBillPayerRequest(bensId))
        assertThat(bill(BILL_1).payer?.paymentQrProfile).isNull()

        // Ben signs in: his QR stays up until he decides for himself.
        add(picture)
        run("UPDATE bill_participants SET linked_user_id='$MEI' WHERE id='$bensId'")
        assertThat(bill(BILL_1).payer?.qrStatus).isEqualTo(PayerQrStatus.shown)
        assertThrows<BillValidationException> { add(picture) }
        assertThat(bills.answerPayerQr(MEI, LINK_1, PayerQrRequest(ben, show = false)).payer?.qrStatus).isEqualTo(PayerQrStatus.declined)
        assertThat(count("bill_payer_qrs")).isZero()

        // It stops with the link, and the hourly cleanup deletes it.
        run("UPDATE bill_participants SET linked_user_id=NULL WHERE id='$bensId'")
        add(picture)
        bills.removeEndedPayerQrs()
        assertThat(count("bill_payer_qrs")).isOne()
        run("UPDATE bills SET expires_at=NOW() WHERE id='$BILL_1'")
        assertThat(bill(BILL_1).payer?.paymentQrProfile).isNull()
        bills.removeEndedPayerQrs()
        assertThat(count("bill_payer_qrs")).isZero()
        assertThrows<BillExpiredException> { add(picture) }
        Unit
    }

    @Test
    fun `a split stops at a hundred people`() = runBlocking {
        run(
            """
            INSERT INTO bill_participants(bill_id,display_name,participant_token)
            SELECT '$BILL_3', 'Friend ' || n, 'crowd-token-' || n FROM generate_series(1, 100) AS n
            """
        )
        assertThrows<BillValidationException> { bills.joinGuestBill(LINK_3, JoinBillRequest("Late"), "join-late") }
        assertThrows<BillValidationException> { addPerson(BILL_3, "Late") }
        Unit
    }

    private suspend fun count(table: String): Long =
        databaseClient.sql("SELECT COUNT(*) FROM $table").map { row, _ -> row.get(0, java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()

    private suspend fun bill(id: UUID) = bills.getOwnerBill(OWNER, id)

    private suspend fun person(billId: UUID, name: String) = bill(billId).participants.single { it.displayName == name }

    private suspend fun edit(billId: UUID, vararg items: UpdateBillItemRequest) =
        bills.updateItems(OWNER, billId, UpdateBillItemsRequest(items.toList()))

    private suspend fun addPerson(billId: UUID, name: String): UUID =
        bills.addNamedParticipant(OWNER, billId, AddBillParticipantRequest(name))
            .participants.single { it.displayName == name.trim() }.id

    private suspend fun removePerson(billId: UUID, participantId: UUID) =
        bills.removeNamedParticipant(OWNER, billId, participantId)

    private suspend fun markPaid(billId: UUID, participantId: UUID, isPaid: Boolean = true) =
        bills.markPaid(OWNER, billId, MarkPaidRequest(participantId, isPaid, owed(billId, participantId)))

    /** What the owner's screen says this person owes. */
    private suspend fun owed(billId: UUID, participantId: UUID) = bill(billId).participants.single { it.id == participantId }.totalOwed

    /** Lunch (BILL_1) as the owner's own RM 100 expense. */
    private suspend fun recordLunchAsExpense() = run(
        """
        INSERT INTO transactions(id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at)
        VALUES ('70000000-0000-0000-0000-000000000001','$OWNER',100.0000,'MYR',100.0000,1,'manual','2026-12-20T04:00:00Z');
        UPDATE bills SET source_transaction_id='70000000-0000-0000-0000-000000000001',source_transaction_occurred_at='2026-12-20T04:00:00Z'
        WHERE id='$BILL_1'
        """
    )

    /** What the lunch counts as: paid out, then the owner's own spending. */
    private suspend fun spending(): Pair<String, String> = databaseClient.sql(
        "SELECT amount_myr, personal_amount_myr FROM transaction_spending WHERE id='70000000-0000-0000-0000-000000000001'"
    ).map { row, _ ->
        row.get("amount_myr", java.math.BigDecimal::class.java)!!.toPlainString() to
            row.get("personal_amount_myr", java.math.BigDecimal::class.java)!!.toPlainString()
    }.one().awaitSingle()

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

    /** One tap on a phone. */
    private suspend fun pick(shareToken: String, participantToken: String, item: UUID, shares: Int = 1) =
        bills.pickItem(shareToken, PickBillItemRequest(participantToken, item, shares))

    private suspend fun claim(view: SplitGroupResponse, billId: UUID, itemId: UUID, shares: Int = 1): GuestPicksResponse {
        val bill = view.bills.single { it.billId == billId }
        return pick(bill.shareToken, requireNotNull(bill.viewerParticipantToken), itemId, shares)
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
