package com.duit.bill

import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class BillShareCalculator {
    fun calculate(
        participantItemSubtotal: BigDecimal,
        billSubtotal: BigDecimal,
        taxAmount: BigDecimal,
        serviceCharge: BigDecimal
    ): BillShare {
        val subtotalShare = participantItemSubtotal.setScale(DISPLAY_SCALE, ROUNDING)
        val taxShare = proportionalShare(participantItemSubtotal, billSubtotal, taxAmount)
        val serviceShare = proportionalShare(participantItemSubtotal, billSubtotal, serviceCharge)
        return BillShare(
            subtotalShare = subtotalShare,
            taxShare = taxShare,
            serviceChargeShare = serviceShare,
            totalOwed = subtotalShare.add(taxShare).add(serviceShare).setScale(DISPLAY_SCALE, ROUNDING)
        )
    }

    private fun proportionalShare(
        participantSubtotal: BigDecimal,
        billSubtotal: BigDecimal,
        amount: BigDecimal
    ): BigDecimal {
        if (participantSubtotal <= BigDecimal.ZERO || billSubtotal <= BigDecimal.ZERO || amount <= BigDecimal.ZERO) {
            return BigDecimal.ZERO.setScale(DISPLAY_SCALE, ROUNDING)
        }
        return participantSubtotal
            .divide(billSubtotal, 12, ROUNDING)
            .multiply(amount)
            .setScale(DISPLAY_SCALE, ROUNDING)
    }

    private companion object {
        const val DISPLAY_SCALE = 2
        val ROUNDING: RoundingMode = RoundingMode.HALF_UP
    }
}

data class BillShare(
    val subtotalShare: BigDecimal,
    val taxShare: BigDecimal,
    val serviceChargeShare: BigDecimal,
    val totalOwed: BigDecimal
)
