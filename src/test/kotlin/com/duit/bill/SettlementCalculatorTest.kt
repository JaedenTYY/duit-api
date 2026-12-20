package com.duit.bill

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.util.UUID

class SettlementCalculatorTest {
    private val jae = UUID.fromString("00000000-0000-0000-0000-00000000000a")
    private val alex = UUID.fromString("00000000-0000-0000-0000-00000000000b")
    private val sarah = UUID.fromString("00000000-0000-0000-0000-00000000000c")
    private val members = listOf(jae, alex, sarah)

    private fun even(payer: UUID, each: String) =
        SettlementBill(payer, members.associateWith { BigDecimal(each) })

    @Test
    fun `penang trip nets to two transfers`() {
        val settlement = SettlementCalculator.settle(
            members,
            listOf(
                even(jae, "200.0000"),   // hotel 600
                even(alex, "60.0000"),   // petrol 180
                even(sarah, "80.0000"),  // dinner 240
                even(jae, "30.0000"),    // breakfast 90
                even(alex, "10.0000")    // parking 30
            )
        )

        assertThat(settlement.balances.map { it.net.toPlainString() })
            .containsExactly("310.0000", "-170.0000", "-140.0000")
        assertThat(settlement.transfers).containsExactly(
            SettlementTransfer(alex, jae, BigDecimal("170.0000")),
            SettlementTransfer(sarah, jae, BigDecimal("140.0000"))
        )
        assertThat(settlement.balances.sumOf { it.net }).isEqualByComparingTo("0")
    }

    @Test
    fun `unclaimed value is never charged to anyone`() {
        val bill = SettlementBill(jae, mapOf(jae to BigDecimal("20.0000"), alex to BigDecimal("30.0000")))

        val settlement = SettlementCalculator.settle(members, listOf(bill))

        assertThat(settlement.balances.first { it.memberId == jae }.paid).isEqualByComparingTo("50")
        assertThat(settlement.transfers).containsExactly(SettlementTransfer(alex, jae, BigDecimal("30.0000")))
        assertThat(settlement.balances.sumOf { it.net }).isEqualByComparingTo("0")
    }

    @Test
    fun `cent remainders settle exactly`() {
        val bill = SettlementBill(
            alex,
            mapOf(jae to BigDecimal("33.3400"), alex to BigDecimal("33.3300"), sarah to BigDecimal("33.3300"))
        )

        val settlement = SettlementCalculator.settle(members, listOf(bill))

        assertThat(settlement.transfers.sumOf { it.amount }).isEqualByComparingTo("66.67")
        assertThat(settlement.balances.sumOf { it.net }).isEqualByComparingTo("0")
    }

    @Test
    fun `already even group needs no transfers`() {
        val settlement = SettlementCalculator.settle(members, listOf(even(jae, "10"), even(alex, "10"), even(sarah, "10")))

        assertThat(settlement.transfers).isEmpty()
        assertThat(SettlementCalculator.settle(listOf(jae), emptyList()).transfers).isEmpty()
    }

    @Test
    fun `payer outside the group is rejected`() {
        assertThrows<IllegalArgumentException> {
            SettlementCalculator.settle(listOf(jae), listOf(SettlementBill(alex, emptyMap())))
        }
    }
}
