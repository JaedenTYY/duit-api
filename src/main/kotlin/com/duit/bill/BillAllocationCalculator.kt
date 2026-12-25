package com.duit.bill

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.SupportedCurrency
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

data class BillAllocationInput(
    val currency: SupportedCurrency,
    val subtotal: BigDecimal,
    val taxAmount: BigDecimal,
    val serviceCharge: BigDecimal,
    val totalAmount: BigDecimal,
    val items: List<BillAllocationItem>,
    val participants: List<BillAllocationParticipant>,
    val claims: List<BillAllocationClaim>,
    // Already taken off totalAmount.
    val discountAmount: BigDecimal = BigDecimal.ZERO
)

data class BillAllocationItem(
    val id: UUID,
    val lineTotal: BigDecimal,
    val quantity: BigDecimal = BigDecimal.ONE
)

data class BillAllocationParticipant(
    val id: UUID,
    val joinedAt: Instant,
    // What someone marked as paid was charged. They keep exactly that, and everyone else shares the rest.
    val settled: BillSettledShare? = null
)

data class BillSettledShare(
    val subtotalShare: BigDecimal,
    val taxShare: BigDecimal,
    val serviceChargeShare: BigDecimal,
    val totalOwed: BigDecimal,
    val rounding: BigDecimal = BigDecimal("0.0000")
)

data class BillAllocationClaim(
    val participantId: UUID,
    val itemId: UUID,
    // null: share the line equally with the other sharers. A number: take that many units of the line.
    val quantity: BigDecimal? = null,
    // What someone marked as paid was charged for this line.
    val settledAmount: BigDecimal? = null
)

data class BillAllocationResult(
    val claimAllocations: Map<BillAllocationClaimKey, BigDecimal>,
    val participants: Map<UUID, BillParticipantAllocation>,
    val itemClaimantCounts: Map<UUID, Int>,
    val lineAdjustment: BigDecimal,
    val totalAdjustment: BigDecimal,
    val unallocatedSubtotal: BigDecimal,
    val unallocatedTax: BigDecimal,
    val unallocatedServiceCharge: BigDecimal,
    val unallocatedTotal: BigDecimal,
    // Units taken by quantity claims, per item ("2 of 3 claimed").
    val itemClaimedQuantities: Map<UUID, BigDecimal> = emptyMap(),
    // Lines nobody else can pick from: every unit is claimed, or people who paid had all of it.
    val takenItems: Set<UUID> = emptySet()
)

data class BillAllocationClaimKey(
    val participantId: UUID,
    val itemId: UUID
)

data class BillParticipantAllocation(
    val subtotalShare: BigDecimal,
    val taxShare: BigDecimal,
    val serviceChargeShare: BigDecimal,
    // Includes rounding.
    val totalOwed: BigDecimal,
    val lineAdjustmentShare: BigDecimal,
    val totalAdjustmentShare: BigDecimal,
    val discountShare: BigDecimal = BigDecimal("0.0000"),
    val rounding: BigDecimal = BigDecimal("0.0000")
)

@Component
class BillAllocationCalculator {
    fun calculate(input: BillAllocationInput): BillAllocationResult {
        val scale = input.currency.displayScale
        val subtotalUnits = input.subtotal.toPayableUnits(scale, "subtotal")
        val taxUnits = input.taxAmount.toPayableUnits(scale, "taxAmount")
        val serviceUnits = input.serviceCharge.toPayableUnits(scale, "serviceCharge")
        val totalUnits = input.totalAmount.toPayableUnits(scale, "totalAmount")
        val discountUnits = input.discountAmount.toPayableUnits(scale, "discountAmount")
        val itemUnits = input.items.associate { it.id to it.lineTotal.toPayableUnits(scale, "lineTotal") }
        val itemUnitsSum = itemUnits.values.sum()

        if (subtotalUnits <= 0L) {
            throw BillValidationException("Bill subtotal must be greater than zero payable units")
        }
        if (totalUnits <= 0L) {
            throw BillValidationException("Bill total must be greater than zero payable units")
        }
        if (itemUnitsSum <= 0L) {
            throw BillValidationException("Bill items must contain a positive payable allocation basis")
        }

        val participants = input.participants
            .distinctBy { it.id }
            .sortedWith(compareBy<BillAllocationParticipant> { it.joinedAt }.thenBy { it.id.toString() })
        val participantOrder = participants.mapIndexed { index, participant -> participant.id to index }.toMap()
        val participantIds = participants.map { it.id }.toSet()
        val settledShares = participants.mapNotNull { person -> person.settled?.let { person.id to it } }.toMap()
        val itemIds = itemUnits.keys
        val claimsByItem = input.claims
            .filter { it.participantId in participantIds && it.itemId in itemIds }
            .distinctBy { BillAllocationClaimKey(it.participantId, it.itemId) }
            .groupBy { it.itemId }

        val rawItemUnitsByParticipant = participantIds.associateWith { 0L }.toMutableMap()
        var unallocatedItemUnits = 0L
        val unallocatedByItem = mutableMapOf<UUID, Long>()
        val claimAllocations = mutableMapOf<BillAllocationClaimKey, Long>()
        val claimantCounts = itemUnits.keys.associateWith { claimsByItem[it].orEmpty().size }
        val itemQuantities = input.items.associate { it.id to it.quantity }
        val claimedQuantities = mutableMapOf<UUID, BigDecimal>()
        val takenItems = mutableSetOf<UUID>()

        itemUnits.toSortedMap(compareBy(UUID::toString)).forEach { (itemId, units) ->
            val itemClaims = claimsByItem[itemId].orEmpty()
                .sortedWith(compareBy<BillAllocationClaim> { participantOrder[it.participantId] ?: Int.MAX_VALUE }
                    .thenBy { it.participantId.toString() })
            fun give(claim: BillAllocationClaim, allocated: Long) {
                claimAllocations[BillAllocationClaimKey(claim.participantId, claim.itemId)] = allocated
                rawItemUnitsByParticipant[claim.participantId] =
                    rawItemUnitsByParticipant.getValue(claim.participantId) + allocated
            }
            val lineQuantity = itemQuantities.getValue(itemId)
            val claimed = itemClaims.mapNotNull { it.quantity }.fold(BigDecimal.ZERO) { sum, quantity ->
                if (quantity.signum() <= 0) throw BillValidationException("A claimed quantity must be more than zero")
                sum + quantity
            }
            if (claimed > lineQuantity) throw BillItemOverClaimedException()
            if (claimed.signum() > 0) claimedQuantities[itemId] = claimed.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)

            val (settled, open) = itemClaims.partition { it.settledAmount != null }
            settled.forEach { give(it, requireNotNull(it.settledAmount).toPayableUnits(scale, "settledAmount")) }
            var shareableUnits = units - settled.sumOf { claimAllocations.getValue(BillAllocationClaimKey(it.participantId, itemId)) }
            if (shareableUnits < 0L) throw BillPaidAllocationConflictException()
            val paidInFull = open.isEmpty() && settled.isNotEmpty() && shareableUnits == 0L && units > 0L
            if (claimed >= lineQuantity || paidInFull) takenItems += itemId

            val (counted, sharing) = open.partition { it.quantity != null }
            if (counted.isNotEmpty()) {
                // Each counted claim takes its part of the line; the rest is left for sharers.
                val weights = counted.associate { it.participantId to it.quantity!!.toQuantityUnits() } +
                    (UNALLOCATED_BUCKET to (lineQuantity - claimed).toQuantityUnits())
                val split = allocateByLargestRemainder(shareableUnits, weights, participantOrder)
                counted.forEach { give(it, split.unitsFor(it.participantId)) }
                shareableUnits = split.unitsFor(UNALLOCATED_BUCKET)
            }
            if (sharing.isEmpty()) {
                unallocatedItemUnits += shareableUnits
                unallocatedByItem[itemId] = shareableUnits
            } else {
                val quotient = shareableUnits / sharing.size
                val remainder = (shareableUnits % sharing.size).toInt()
                sharing.forEachIndexed { index, claim -> give(claim, quotient + if (index < remainder) 1L else 0L) }
            }
        }

        fun share(targetUnits: Long, weights: Map<UUID, Long>, settledAmount: (BillSettledShare) -> BigDecimal): Map<UUID, Long> {
            val kept = settledShares.mapValues { settledAmount(it.value).toPayableUnits(scale, "settledShare") }
            return kept + allocateByLargestRemainder(targetUnits - kept.values.sum(), weights - kept.keys, participantOrder)
        }
        val subtotalAllocation =
            share(subtotalUnits, rawItemUnitsByParticipant + (UNALLOCATED_BUCKET to unallocatedItemUnits)) { it.subtotalShare }
        val taxAllocation = share(taxUnits, subtotalAllocation) { it.taxShare }
        val serviceAllocation = share(serviceUnits, subtotalAllocation) { it.serviceChargeShare }
        val totalAllocation = share(totalUnits, subtotalAllocation) { it.totalOwed - it.rounding }
        // Only explains the total, which is settled above.
        val discountAllocation = allocateByLargestRemainder(discountUnits, subtotalAllocation, participantOrder)

        val participantAllocations = participants.associate { participant ->
            val rawItems = rawItemUnitsByParticipant.getValue(participant.id)
            val subtotal = subtotalAllocation.unitsFor(participant.id)
            val tax = taxAllocation.unitsFor(participant.id)
            val service = serviceAllocation.unitsFor(participant.id)
            val exactTotal = totalAllocation.unitsFor(participant.id)
            val rounding = settledShares[participant.id]?.rounding?.toPayableUnits(scale, "settledRounding")
                ?: (roundUpToCoin(exactTotal, input.currency) - exactTotal)
            val total = exactTotal + rounding
            val discount = discountAllocation.unitsFor(participant.id)
            participant.id to BillParticipantAllocation(
                subtotalShare = subtotal.toAmount(scale),
                taxShare = tax.toAmount(scale),
                serviceChargeShare = service.toAmount(scale),
                totalOwed = total.toAmount(scale),
                lineAdjustmentShare = (subtotal - rawItems).toSignedAmount(scale),
                totalAdjustmentShare = (total + discount - subtotal - tax - service).toSignedAmount(scale),
                discountShare = discount.toAmount(scale),
                rounding = rounding.toAmount(scale)
            )
        }

        return BillAllocationResult(
            claimAllocations = claimAllocations.mapValues { it.value.toAmount(scale) },
            participants = participantAllocations,
            itemClaimantCounts = claimantCounts,
            lineAdjustment = (subtotalUnits - itemUnitsSum).toSignedAmount(scale),
            totalAdjustment = (totalUnits + discountUnits - subtotalUnits - taxUnits - serviceUnits).toSignedAmount(scale),
            unallocatedSubtotal = subtotalAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedTax = taxAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedServiceCharge = serviceAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedTotal = totalAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            itemClaimedQuantities = claimedQuantities,
            takenItems = takenItems
        ).also { it.assertConservation(input, scale, unallocatedByItem.mapValues { (_, units) -> units.toAmount(scale) }) }
    }

    private fun allocateByLargestRemainder(
        targetUnits: Long,
        weights: Map<UUID, Long>,
        participantOrder: Map<UUID, Int>
    ): Map<UUID, Long> {
        if (targetUnits == 0L) return weights.keys.associateWith { 0L }
        val denominatorUnits = weights.values.sum()
        // Only amounts already paid can leave less than nothing to share out, or an amount with nobody to take it.
        if (targetUnits < 0L || denominatorUnits <= 0L) throw BillPaidAllocationConflictException()
        val target = BigInteger.valueOf(targetUnits)
        val denominator = BigInteger.valueOf(denominatorUnits)
        val floors = weights.mapValues { (_, weight) ->
            target.multiply(BigInteger.valueOf(weight)).divide(denominator).longValueExact()
        }
        val floorTotal = floors.values.sum()
        val leftover = (targetUnits - floorTotal).toInt()
        if (leftover == 0) return floors
        val ordered = weights.keys.sortedWith { left, right ->
            val leftRemainder = target.multiply(BigInteger.valueOf(weights.getValue(left))).mod(denominator)
            val rightRemainder = target.multiply(BigInteger.valueOf(weights.getValue(right))).mod(denominator)
            when {
                leftRemainder != rightRemainder -> rightRemainder.compareTo(leftRemainder)
                left == UNALLOCATED_BUCKET && right != UNALLOCATED_BUCKET -> -1
                right == UNALLOCATED_BUCKET && left != UNALLOCATED_BUCKET -> 1
                else -> compareValuesBy(
                    left,
                    right,
                    { participantOrder[it] ?: Int.MAX_VALUE },
                    { it.toString() }
                )
            }
        }
        return floors.toMutableMap().apply {
            ordered.take(leftover).forEach { this[it] = getValue(it) + 1L }
        }
    }

    /** Ringgit has no coin below 5 sen, so nobody is asked for one. Whoever paid the bill gets the difference. */
    private fun roundUpToCoin(units: Long, currency: SupportedCurrency): Long =
        if (currency == SupportedCurrency.MYR) (units + 4L) / 5L * 5L else units

    private fun Map<UUID, Long>.unitsFor(id: UUID): Long = this[id] ?: 0L

    private fun BigDecimal.toPayableUnits(scale: Int, field: String): Long {
        FinancialDecimalPolicy.validateNonNegativeAmount(this, field)
        return setScale(scale, FinancialDecimalPolicy.ROUNDING_MODE)
            .movePointRight(scale)
            .longValueExact()
    }

    private fun Long.toAmount(scale: Int): BigDecimal =
        toSignedAmount(scale).also { FinancialDecimalPolicy.validateNonNegativeAmount(it, "allocation") }

    private fun Long.toSignedAmount(scale: Int): BigDecimal =
        BigDecimal.valueOf(this).movePointLeft(scale).setScale(FinancialDecimalPolicy.AMOUNT_SCALE, RoundingMode.UNNECESSARY)

    private fun BigDecimal.toQuantityUnits(): Long =
        setScale(FinancialDecimalPolicy.AMOUNT_SCALE, RoundingMode.UNNECESSARY).unscaledValue().longValueExact()

    private fun BillAllocationResult.assertConservation(input: BillAllocationInput, scale: Int, unallocatedByItem: Map<UUID, BigDecimal>) {
        val claimByItem = claimAllocations.entries.groupBy { it.key.itemId }
        input.items.forEach { item ->
            val claimed = claimByItem[item.id].orEmpty().fold(BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)) {
                sum, entry -> sum + entry.value
            }.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            val unallocated = unallocatedByItem[item.id] ?: BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            val expected = item.lineTotal.setScale(scale, FinancialDecimalPolicy.ROUNDING_MODE)
                .setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            if (claimed + unallocated != expected) {
                throw BillValidationException("Bill item allocation does not conserve item amount")
            }
        }
        fun participantSum(selector: (BillParticipantAllocation) -> BigDecimal): BigDecimal =
            participants.values.fold(BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)) { sum, allocation ->
                (sum + selector(allocation)).setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            }
        fun rounded(value: BigDecimal): BigDecimal =
            value.setScale(scale, FinancialDecimalPolicy.ROUNDING_MODE).setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
        if (participantSum { it.subtotalShare } + unallocatedSubtotal != rounded(input.subtotal)) {
            throw BillValidationException("Bill subtotal allocation does not conserve subtotal")
        }
        if (participantSum { it.taxShare } + unallocatedTax != rounded(input.taxAmount)) {
            throw BillValidationException("Bill tax allocation does not conserve tax")
        }
        if (participantSum { it.serviceChargeShare } + unallocatedServiceCharge != rounded(input.serviceCharge)) {
            throw BillValidationException("Bill service allocation does not conserve service charge")
        }
        if (participantSum { it.totalOwed - it.rounding } + unallocatedTotal != rounded(input.totalAmount)) {
            throw BillValidationException("Bill total allocation does not conserve grand total")
        }
    }

    private companion object {
        val UNALLOCATED_BUCKET: UUID = UUID(0L, 0L)
    }
}
