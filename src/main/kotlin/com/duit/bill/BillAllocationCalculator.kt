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
    val claims: List<BillAllocationClaim>
)

data class BillAllocationItem(
    val id: UUID,
    val lineTotal: BigDecimal
)

data class BillAllocationParticipant(
    val id: UUID,
    val joinedAt: Instant
)

data class BillAllocationClaim(
    val participantId: UUID,
    val itemId: UUID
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
    val unallocatedTotal: BigDecimal
)

data class BillAllocationClaimKey(
    val participantId: UUID,
    val itemId: UUID
)

data class BillParticipantAllocation(
    val subtotalShare: BigDecimal,
    val taxShare: BigDecimal,
    val serviceChargeShare: BigDecimal,
    val totalOwed: BigDecimal,
    val lineAdjustmentShare: BigDecimal,
    val totalAdjustmentShare: BigDecimal
)

@Component
class BillAllocationCalculator {
    fun calculate(input: BillAllocationInput): BillAllocationResult {
        val scale = input.currency.displayScale
        val subtotalUnits = input.subtotal.toPayableUnits(scale, "subtotal")
        val taxUnits = input.taxAmount.toPayableUnits(scale, "taxAmount")
        val serviceUnits = input.serviceCharge.toPayableUnits(scale, "serviceCharge")
        val totalUnits = input.totalAmount.toPayableUnits(scale, "totalAmount")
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
        val itemIds = itemUnits.keys
        val claimsByItem = input.claims
            .filter { it.participantId in participantIds && it.itemId in itemIds }
            .distinctBy { BillAllocationClaimKey(it.participantId, it.itemId) }
            .groupBy { it.itemId }

        val rawItemUnitsByParticipant = participantIds.associateWith { 0L }.toMutableMap()
        var unallocatedItemUnits = 0L
        val claimAllocations = mutableMapOf<BillAllocationClaimKey, Long>()
        val claimantCounts = itemUnits.keys.associateWith { claimsByItem[it].orEmpty().size }

        itemUnits.toSortedMap(compareBy(UUID::toString)).forEach { (itemId, units) ->
            val itemClaims = claimsByItem[itemId].orEmpty()
                .sortedWith(compareBy<BillAllocationClaim> { participantOrder[it.participantId] ?: Int.MAX_VALUE }
                    .thenBy { it.participantId.toString() })
            if (itemClaims.isEmpty()) {
                unallocatedItemUnits += units
            } else {
                val quotient = units / itemClaims.size
                val remainder = (units % itemClaims.size).toInt()
                itemClaims.forEachIndexed { index, claim ->
                    val allocated = quotient + if (index < remainder) 1L else 0L
                    claimAllocations[BillAllocationClaimKey(claim.participantId, claim.itemId)] = allocated
                    rawItemUnitsByParticipant[claim.participantId] =
                        rawItemUnitsByParticipant.getValue(claim.participantId) + allocated
                }
            }
        }

        val subtotalWeights = rawItemUnitsByParticipant + (UNALLOCATED_BUCKET to unallocatedItemUnits)
        val subtotalAllocation = allocateByLargestRemainder(
            targetUnits = subtotalUnits,
            denominatorUnits = itemUnitsSum,
            weights = subtotalWeights,
            participantOrder = participantOrder
        )
        val taxAllocation = allocateByLargestRemainder(
            targetUnits = taxUnits,
            denominatorUnits = subtotalUnits,
            weights = subtotalAllocation,
            participantOrder = participantOrder
        )
        val serviceAllocation = allocateByLargestRemainder(
            targetUnits = serviceUnits,
            denominatorUnits = subtotalUnits,
            weights = subtotalAllocation,
            participantOrder = participantOrder
        )
        val totalAllocation = allocateByLargestRemainder(
            targetUnits = totalUnits,
            denominatorUnits = subtotalUnits,
            weights = subtotalAllocation,
            participantOrder = participantOrder
        )

        val participantAllocations = participants.associate { participant ->
            val rawItems = rawItemUnitsByParticipant.getValue(participant.id)
            val subtotal = subtotalAllocation.unitsFor(participant.id)
            val tax = taxAllocation.unitsFor(participant.id)
            val service = serviceAllocation.unitsFor(participant.id)
            val total = totalAllocation.unitsFor(participant.id)
            participant.id to BillParticipantAllocation(
                subtotalShare = subtotal.toAmount(scale),
                taxShare = tax.toAmount(scale),
                serviceChargeShare = service.toAmount(scale),
                totalOwed = total.toAmount(scale),
                lineAdjustmentShare = (subtotal - rawItems).toSignedAmount(scale),
                totalAdjustmentShare = (total - subtotal - tax - service).toSignedAmount(scale)
            )
        }

        return BillAllocationResult(
            claimAllocations = claimAllocations.mapValues { it.value.toAmount(scale) },
            participants = participantAllocations,
            itemClaimantCounts = claimantCounts,
            lineAdjustment = (subtotalUnits - itemUnitsSum).toSignedAmount(scale),
            totalAdjustment = (totalUnits - subtotalUnits - taxUnits - serviceUnits).toSignedAmount(scale),
            unallocatedSubtotal = subtotalAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedTax = taxAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedServiceCharge = serviceAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale),
            unallocatedTotal = totalAllocation.unitsFor(UNALLOCATED_BUCKET).toAmount(scale)
        ).also { it.assertConservation(input, scale) }
    }

    private fun allocateByLargestRemainder(
        targetUnits: Long,
        denominatorUnits: Long,
        weights: Map<UUID, Long>,
        participantOrder: Map<UUID, Int>
    ): Map<UUID, Long> {
        if (targetUnits == 0L) return weights.keys.associateWith { 0L }
        if (denominatorUnits <= 0L) throw BillValidationException("Bill allocation denominator must be positive")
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

    private fun BillAllocationResult.assertConservation(input: BillAllocationInput, scale: Int) {
        val claimByItem = claimAllocations.entries.groupBy { it.key.itemId }
        input.items.forEach { item ->
            val claimed = claimByItem[item.id].orEmpty().fold(BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)) {
                sum, entry -> sum + entry.value
            }.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
            val unallocated = if (itemClaimantCounts[item.id] == 0) item.lineTotal.setScale(scale, FinancialDecimalPolicy.ROUNDING_MODE)
                .setScale(FinancialDecimalPolicy.AMOUNT_SCALE) else BigDecimal.ZERO.setScale(FinancialDecimalPolicy.AMOUNT_SCALE)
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
        if (participantSum { it.totalOwed } + unallocatedTotal != rounded(input.totalAmount)) {
            throw BillValidationException("Bill total allocation does not conserve grand total")
        }
    }

    private companion object {
        val UNALLOCATED_BUCKET: UUID = UUID(0L, 0L)
    }
}
