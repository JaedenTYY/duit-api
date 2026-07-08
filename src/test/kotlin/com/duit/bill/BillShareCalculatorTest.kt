package com.duit.bill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class BillShareCalculatorTest {
    private val calculator = BillShareCalculator()

    @Test
    fun `allocates tax and service charge proportionally`() {
        val share = calculator.calculate(
            participantItemSubtotal = BigDecimal("40.00"),
            billSubtotal = BigDecimal("100.00"),
            taxAmount = BigDecimal("10.00"),
            serviceCharge = BigDecimal("5.00")
        )

        assertEquals(BigDecimal("40.00"), share.subtotalShare)
        assertEquals(BigDecimal("4.00"), share.taxShare)
        assertEquals(BigDecimal("2.00"), share.serviceChargeShare)
        assertEquals(BigDecimal("46.00"), share.totalOwed)
    }

    @Test
    fun `rounds participant shares to two decimals`() {
        val share = calculator.calculate(
            participantItemSubtotal = BigDecimal("33.335"),
            billSubtotal = BigDecimal("100.00"),
            taxAmount = BigDecimal("6.00"),
            serviceCharge = BigDecimal("0.00")
        )

        assertEquals(BigDecimal("33.34"), share.subtotalShare)
        assertEquals(BigDecimal("2.00"), share.taxShare)
        assertEquals(BigDecimal("0.00"), share.serviceChargeShare)
        assertEquals(BigDecimal("35.34"), share.totalOwed)
    }
}
