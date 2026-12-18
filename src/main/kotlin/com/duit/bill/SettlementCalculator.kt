package com.duit.bill

import java.math.BigDecimal
import java.util.UUID

data class SettlementBill(
    val paidByMemberId: UUID,
    /** What each member consumed on this bill (their claimed share). Unclaimed value is not included. */
    val owedByMember: Map<UUID, BigDecimal>
)

data class SettlementBalance(
    val memberId: UUID,
    val paid: BigDecimal,
    val owed: BigDecimal,
    /** Positive: the group owes this member. Negative: this member owes the group. */
    val net: BigDecimal
)

data class SettlementTransfer(val fromMemberId: UUID, val toMemberId: UUID, val amount: BigDecimal)

data class Settlement(val balances: List<SettlementBalance>, val transfers: List<SettlementTransfer>)

/**
 * Nets every bill in a group and proposes the fewest-ish transfers to settle it.
 *
 * A payer is credited only with what members actually claimed, so unclaimed value never turns
 * into a debt and the nets always sum to exactly zero. Greedy matching (largest debtor pays the
 * largest creditor) needs at most n-1 transfers; finding the true minimum is NP-hard and not worth it here.
 */
object SettlementCalculator {
    fun settle(memberIds: List<UUID>, bills: List<SettlementBill>): Settlement {
        val zero = BigDecimal.ZERO.setScale(4)
        val paid = memberIds.associateWith { zero }.toMutableMap()
        val owed = memberIds.associateWith { zero }.toMutableMap()
        for (bill in bills) {
            require(bill.paidByMemberId in paid) { "Payer must be a group member" }
            for ((member, amount) in bill.owedByMember) {
                require(member in owed) { "Participant must be a group member" }
                require(amount.signum() >= 0) { "Owed amounts must not be negative" }
                owed[member] = owed.getValue(member) + amount
                paid[bill.paidByMemberId] = paid.getValue(bill.paidByMemberId) + amount
            }
        }
        val balances = memberIds.map { id ->
            SettlementBalance(id, paid.getValue(id), owed.getValue(id), paid.getValue(id) - owed.getValue(id))
        }

        // Member order breaks ties, so the same ledger always yields the same transfers.
        val creditors = balances.filter { it.net.signum() > 0 }.map { it.memberId to it.net }.toMutableList()
        val debtors = balances.filter { it.net.signum() < 0 }.map { it.memberId to it.net.negate() }.toMutableList()
        val transfers = mutableListOf<SettlementTransfer>()
        while (creditors.isNotEmpty() && debtors.isNotEmpty()) {
            val creditor = creditors.maxWith(compareBy { it.second })
            val debtor = debtors.maxWith(compareBy { it.second })
            val amount = creditor.second.min(debtor.second)
            transfers += SettlementTransfer(debtor.first, creditor.first, amount)
            replaceOrRemove(creditors, creditor, creditor.second - amount)
            replaceOrRemove(debtors, debtor, debtor.second - amount)
        }
        return Settlement(balances, transfers)
    }

    private fun replaceOrRemove(list: MutableList<Pair<UUID, BigDecimal>>, entry: Pair<UUID, BigDecimal>, left: BigDecimal) {
        val index = list.indexOf(entry)
        if (left.signum() == 0) list.removeAt(index) else list[index] = entry.first to left
    }
}
