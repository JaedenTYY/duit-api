package com.duit.bill

import com.duit.financial.SupportedCurrency
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

class BillAllocationCalculatorTest {
    private val calculator = BillAllocationCalculator()

    @Test
    fun `splits MYR item payable remainders deterministically`() {
        assertItemSplit("10.0000", 3, listOf("3.3400", "3.3300", "3.3300"))
        assertItemSplit("0.0100", 2, listOf("0.0100", "0.0000"))
        assertItemSplit("0.0500", 3, listOf("0.0200", "0.0200", "0.0100"))
    }

    @Test
    fun `quantity claims take their units and sharers split what is left`() {
        val alice = UUID(0L, 1L)
        val bob = UUID(0L, 2L)
        val cara = UUID(0L, 3L)
        val tehTarik = UUID(1L, 1L)
        fun split(vararg claims: BillAllocationClaim) = calculator.calculate(
            BillAllocationInput(
                currency = SupportedCurrency.MYR,
                subtotal = BigDecimal("9.0000"), taxAmount = BigDecimal.ZERO, serviceCharge = BigDecimal.ZERO,
                totalAmount = BigDecimal("9.0000"),
                items = listOf(BillAllocationItem(tehTarik, BigDecimal("9.0000"), BigDecimal("3.0000"))),
                participants = listOf(alice, bob, cara).mapIndexed { i, id -> BillAllocationParticipant(id, Instant.EPOCH.plusSeconds(i.toLong())) },
                claims = claims.toList()
            )
        )

        // Alice had 2 of 3; Bob had the third.
        val counted = split(
            BillAllocationClaim(alice, tehTarik, BigDecimal("2")),
            BillAllocationClaim(bob, tehTarik, BigDecimal("1"))
        )
        assertEquals(BigDecimal("6.0000"), counted.participants.getValue(alice).totalOwed)
        assertEquals(BigDecimal("3.0000"), counted.participants.getValue(bob).totalOwed)
        assertEquals(BigDecimal("3.0000"), counted.itemClaimedQuantities.getValue(tehTarik))

        // Alice had 2; nobody claimed the third yet, so it stays unclaimed.
        val partial = split(BillAllocationClaim(alice, tehTarik, BigDecimal("2")))
        assertEquals(BigDecimal("6.0000"), partial.participants.getValue(alice).totalOwed)
        assertEquals(BigDecimal("3.0000"), partial.unallocatedTotal)

        // Alice had 1; Bob and Cara shared the other 2.
        val mixed = split(
            BillAllocationClaim(alice, tehTarik, BigDecimal("1")),
            BillAllocationClaim(bob, tehTarik),
            BillAllocationClaim(cara, tehTarik)
        )
        assertEquals(BigDecimal("3.0000"), mixed.participants.getValue(alice).totalOwed)
        assertEquals(BigDecimal("3.0000"), mixed.participants.getValue(bob).totalOwed)
        assertEquals(BigDecimal("3.0000"), mixed.participants.getValue(cara).totalOwed)
        assertEquals(BigDecimal("0.0000"), mixed.unallocatedTotal)

        // Claiming more than the line has is refused.
        val over = runCatching {
            split(BillAllocationClaim(alice, tehTarik, BigDecimal("2")), BillAllocationClaim(bob, tehTarik, BigDecimal("2")))
        }.exceptionOrNull()
        assertTrue(over is BillItemOverClaimedException)
    }

    @Test
    fun `an item is taken when every share is claimed or people who paid had all of it`() {
        val (alice, bob) = listOf(UUID(0L, 1L), UUID(0L, 2L))
        val (teh, rice, water) = listOf(UUID(1L, 1L), UUID(1L, 2L), UUID(1L, 3L))
        fun taken(aliceHasPaid: Boolean, vararg claims: BillAllocationClaim) = calculator.calculate(
            BillAllocationInput(
                currency = SupportedCurrency.MYR,
                subtotal = BigDecimal("15.0000"), taxAmount = BigDecimal.ZERO, serviceCharge = BigDecimal.ZERO,
                totalAmount = BigDecimal("15.0000"),
                items = listOf(
                    BillAllocationItem(teh, BigDecimal("6.0000"), BigDecimal("2.0000")),
                    BillAllocationItem(rice, BigDecimal("9.0000")),
                    BillAllocationItem(water, BigDecimal.ZERO)
                ),
                participants = listOf(
                    BillAllocationParticipant(
                        alice, Instant.EPOCH,
                        BigDecimal("9.0000").let { BillSettledShare(it, BigDecimal.ZERO, BigDecimal.ZERO, it) }.takeIf { aliceHasPaid }
                    ),
                    BillAllocationParticipant(bob, Instant.EPOCH)
                ),
                claims = claims.toList()
            )
        ).takenItems

        assertEquals(emptySet<UUID>(), taken(false, BillAllocationClaim(alice, teh, BigDecimal.ONE), BillAllocationClaim(alice, rice)))
        assertEquals(
            setOf(teh), taken(false, BillAllocationClaim(alice, teh, BigDecimal.ONE), BillAllocationClaim(bob, teh, BigDecimal.ONE))
        )
        // A dish can always be shared with one more person, until someone has paid for all of it.
        assertEquals(
            setOf(rice),
            taken(
                true,
                BillAllocationClaim(alice, rice, settledAmount = BigDecimal("9.0000")),
                BillAllocationClaim(alice, water, settledAmount = BigDecimal.ZERO)
            )
        )
    }

    @Test
    fun `people marked as paid keep their exact amounts while everyone else goes on picking`() {
        val random = Random(20261225)
        var taps = 0
        repeat(400) { case ->
            val people = List(random.nextInt(2, 15)) { UUID(0L, it + 1L) }
            val lines = List(random.nextInt(1, 10)) {
                BillAllocationItem(UUID(1L, it + 1L), BigDecimal(random.nextInt(100, 5_000)).movePointLeft(2), BigDecimal(random.nextInt(1, 5)))
            }
            val subtotal = lines.sumOf { it.lineTotal }
            val (tax, service) = List(2) { BigDecimal(random.nextInt(0, 800)).movePointLeft(2) }
            // Printed totals are often a few sen away from their parts.
            val total = subtotal + tax + service + BigDecimal(random.nextInt(-2, 3)).movePointLeft(2)
            val picks = mutableMapOf<BillAllocationClaimKey, BigDecimal?>()
            val settled = mutableMapOf<UUID, BillSettledShare>()
            val settledLines = mutableMapOf<BillAllocationClaimKey, BigDecimal>()
            fun split() = calculator.calculate(
                BillAllocationInput(
                    SupportedCurrency.MYR, subtotal, tax, service, total, lines,
                    people.map { BillAllocationParticipant(it, Instant.EPOCH, settled[it]) },
                    picks.map { (key, shares) -> BillAllocationClaim(key.participantId, key.itemId, shares, settledLines[key]) }
                )
            )

            var now = split()
            repeat(40) {
                val person = people.random(random)
                if (person in settled) return@repeat
                val share = now.participants.getValue(person)
                if (random.nextInt(8) == 0 && share.totalOwed.signum() > 0) {
                    settled[person] = BillSettledShare(share.subtotalShare, share.taxShare, share.serviceChargeShare, share.totalOwed, share.rounding)
                    settledLines += now.claimAllocations.filterKeys { it.participantId == person }
                } else {
                    val line = lines.random(random)
                    val key = BillAllocationClaimKey(person, line.id)
                    if (key in picks) picks -= key
                    else if (line.id in now.takenItems) return@repeat
                    else picks[key] = BigDecimal.ONE.takeIf { line.quantity > BigDecimal.ONE }
                    taps++
                }
                now = split()
                settled.forEach { (id, paid) ->
                    val kept = now.participants.getValue(id)
                    assertEquals(paid, BillSettledShare(kept.subtotalShare, kept.taxShare, kept.serviceChargeShare, kept.totalOwed, kept.rounding), "case $case")
                }
                assertEquals(settledLines, now.claimAllocations.filterKeys { it in settledLines }, "case $case")
                assertEquals(0, total.compareTo(now.participants.values.sumOf { it.exactOwed() } + now.unallocatedTotal), "case $case")
            }
        }
        assertTrue(taps > 5_000, "only $taps taps were tried")
    }

    @Test
    fun `fully allocated subtotal and tax conserve grand total`() {
        val result = calculate(
            subtotal = "100.0000",
            tax = "6.0000",
            service = "0.0000",
            total = "106.0000",
            itemTotals = listOf("33.3333", "33.3333", "33.3334"),
            participantCount = 3,
            claims = listOf(0 to 0, 1 to 1, 2 to 2)
        )

        assertEquals(listOf("35.3500", "35.3500", "35.3500"), result.participantTotals())
        assertEquals("0.0000", result.unallocatedTotal.toPlainString())
        assertEquals("106.0000", result.participants.values.fold(BigDecimal.ZERO) { sum, allocation -> sum + allocation.exactOwed() }.plain())
    }

    @Test
    fun `uneven subtotal weights allocate tax service and total directly`() {
        val result = calculate(
            subtotal = "100.0000",
            tax = "6.0000",
            service = "10.0000",
            total = "116.0000",
            itemTotals = listOf("70.0000", "30.0000"),
            participantCount = 2,
            claims = listOf(0 to 0, 1 to 1)
        )

        assertEquals(listOf("81.2000", "34.8000"), result.participantTotals())
    }

    @Test
    fun `a discount on the whole bill is shared by what each person had`() {
        val people = listOf(UUID(0L, 1L), UUID(0L, 2L))
        val items = listOf(UUID(1L, 1L), UUID(1L, 2L), UUID(1L, 3L))
        // 25% off RM 116.00, tax and service included, with a RM 10.00 item nobody has claimed.
        val result = calculator.calculate(
            BillAllocationInput(
                currency = SupportedCurrency.MYR,
                subtotal = BigDecimal("100.0000"), taxAmount = BigDecimal("6.0000"), serviceCharge = BigDecimal("10.0000"),
                totalAmount = BigDecimal("87.0000"),
                items = items.zip(listOf("60.0000", "30.0000", "10.0000")) { id, amount -> BillAllocationItem(id, BigDecimal(amount)) },
                participants = people.map { BillAllocationParticipant(it, Instant.EPOCH) },
                claims = listOf(BillAllocationClaim(people[0], items[0]), BillAllocationClaim(people[1], items[1])),
                discountAmount = BigDecimal("29.0000")
            )
        )

        val first = result.participants.getValue(people[0])
        assertEquals("52.2000", first.totalOwed.toPlainString())
        assertEquals("17.4000", first.discountShare.toPlainString())
        assertEquals("0.0000", first.totalAdjustmentShare.toPlainString())
        assertEquals("26.1000", result.participants.getValue(people[1]).totalOwed.toPlainString())
        assertEquals("8.7000", result.unallocatedTotal.toPlainString())
        // The discount is explained, so it is not also reported as a receipt mismatch.
        assertEquals("0.0000", result.totalAdjustment.toPlainString())
    }

    @Test
    fun `partial bill keeps unallocated tax and total instead of charging active participants`() {
        val result = calculate(
            subtotal = "100.0000",
            tax = "6.0000",
            service = "0.0000",
            total = "106.0000",
            itemTotals = listOf("50.0000", "50.0000"),
            participantCount = 1,
            claims = listOf(0 to 0)
        )

        assertEquals("3.0000", result.participants.values.single().taxShare.toPlainString())
        assertEquals("3.0000", result.unallocatedTax.toPlainString())
        assertEquals("53.0000", result.participants.values.single().totalOwed.toPlainString())
        assertEquals("53.0000", result.unallocatedTotal.toPlainString())
    }

    @Test
    fun `receipt reconciliation can be positive or negative and still conserves total`() {
        val positiveLine = calculate(
            subtotal = "12.0000",
            tax = "0.0000",
            service = "0.0000",
            total = "12.0000",
            itemTotals = listOf("10.0000"),
            participantCount = 1,
            claims = listOf(0 to 0)
        )
        val negativeTotal = calculate(
            subtotal = "10.0000",
            tax = "1.0000",
            service = "1.0000",
            total = "11.0000",
            itemTotals = listOf("10.0000"),
            participantCount = 1,
            claims = listOf(0 to 0)
        )

        assertEquals("2.0000", positiveLine.lineAdjustment.toPlainString())
        assertEquals("-1.0000", negativeTotal.totalAdjustment.toPlainString())
        assertEquals("11.0000", negativeTotal.participants.values.single().totalOwed.toPlainString())
    }

    @Test
    fun `many participants conserve one ringgit exactly`() {
        val result = calculate(
            subtotal = "1.0000",
            tax = "0.0000",
            service = "0.0000",
            total = "1.0000",
            itemTotals = listOf("1.0000"),
            participantCount = 100,
            claims = (0 until 100).map { it to 0 }
        )

        assertEquals(100, result.participants.size)
        assertEquals(setOf("0.0500"), result.participantTotals().toSet())
        assertEquals("1.0000", result.participants.values.fold(BigDecimal.ZERO) { sum, allocation -> sum + allocation.exactOwed() }.plain())
    }

    @Test
    fun `ringgit shares round up to the next 5 sen and other currencies do not`() {
        fun owes(price: String, currency: SupportedCurrency = SupportedCurrency.MYR) = calculate(
            currency = currency, subtotal = price, tax = "0.0000", service = "0.0000", total = price,
            itemTotals = listOf(price), participantCount = 1, claims = listOf(0 to 0)
        ).participants.values.single()

        assertEquals("12.4500", owes("12.4100").totalOwed.toPlainString())
        assertEquals("0.0400", owes("12.4100").rounding.toPlainString())
        assertEquals("0.0400", owes("12.4100").totalAdjustmentShare.toPlainString())
        assertEquals("12.4500", owes("12.4500").totalOwed.toPlainString())
        assertEquals("0.0000", owes("12.4500").rounding.toPlainString())
        assertEquals("12.5000", owes("12.4600").totalOwed.toPlainString())
        assertEquals("12.4100", owes("12.4100", SupportedCurrency.SGD).totalOwed.toPlainString())
    }

    @Test
    fun `IDR uses zero-decimal payable units padded to scale four`() {
        val result = calculate(
            currency = SupportedCurrency.IDR,
            subtotal = "125.0000",
            tax = "0.0000",
            service = "0.0000",
            total = "125.0000",
            itemTotals = listOf("125.0000"),
            participantCount = 1,
            claims = listOf(0 to 0)
        )

        assertEquals("125.0000", result.participants.values.single().totalOwed.toPlainString())
    }

    @Test
    fun `deterministic generated allocations conserve components and ignore input collection order`() {
        val random = Random(20260812)
        repeat(100) {
            val participantCount = random.nextInt(1, 20)
            val itemCount = random.nextInt(1, 20)
            val itemTotals = List(itemCount) { BigDecimal(random.nextInt(1, 5_000)).movePointLeft(2).plain() }
            val subtotal = itemTotals.map(::BigDecimal).fold(BigDecimal.ZERO) { sum, amount -> sum + amount }.plain()
            val tax = BigDecimal(random.nextInt(0, 2_000)).movePointLeft(2).plain()
            val service = BigDecimal(random.nextInt(0, 2_000)).movePointLeft(2).plain()
            val total = (BigDecimal(subtotal) + BigDecimal(tax) + BigDecimal(service)).plain()
            val claims = (0 until itemCount).flatMap { item ->
                (0 until participantCount).filter { random.nextBoolean() }.map { it to item }
            }.ifEmpty { listOf(0 to 0) }

            val first = calculate(subtotal, tax, service, total, itemTotals, participantCount, claims)
            val second = calculate(subtotal, tax, service, total, itemTotals.reversed(), participantCount, remapClaimsForReversedItems(claims, itemCount))

            assertEquals(first.participantTotals(), second.participantTotals())
            assertEquals(
                BigDecimal(total).setScale(4),
                (first.participants.values.fold(BigDecimal.ZERO) { sum, allocation -> sum + allocation.exactOwed() } + first.unallocatedTotal).setScale(4)
            )
            first.participants.values.forEach { assert(it.totalOwed.signum() >= 0) }
        }
    }

    @Test
    fun `seeded property allocations conserve totals stay non-negative and keep unclaimed basis explicit`() {
        val seed = 20260820
        val random = Random(seed)

        repeat(300) { caseIndex ->
            val currency = when (caseIndex % 5) {
                0 -> SupportedCurrency.IDR
                1 -> SupportedCurrency.SGD
                2 -> SupportedCurrency.USD
                3 -> SupportedCurrency.THB
                else -> SupportedCurrency.MYR
            }
            val participantCount = random.nextInt(1, 12)
            val itemCount = random.nextInt(1, 16)
            val itemTotals = List(itemCount) { randomPositiveAmount(random, currency) }
            val subtotal = itemTotals.map(::BigDecimal).fold(BigDecimal.ZERO, BigDecimal::add).plain()
            val tax = randomNonNegativeAmount(random, currency)
            val service = randomNonNegativeAmount(random, currency)
            val total = (BigDecimal(subtotal) + BigDecimal(tax) + BigDecimal(service)).plain()
            val claims = generatedClaims(random, participantCount, itemCount)
            val result = calculate(
                currency = currency,
                subtotal = subtotal,
                tax = tax,
                service = service,
                total = total,
                itemTotals = itemTotals,
                participantCount = participantCount,
                claims = claims
            )
            val repeated = calculate(
                currency = currency,
                subtotal = subtotal,
                tax = tax,
                service = service,
                total = total,
                itemTotals = itemTotals,
                participantCount = participantCount,
                claims = claims
            )

            assertEquals(result, repeated, "seed=$seed case=$caseIndex must be deterministic")
            assertEquals(
                BigDecimal(total).setScale(4),
                result.participants.values.fold(result.unallocatedTotal) { sum, allocation ->
                    sum + allocation.exactOwed()
                }.setScale(4),
                "seed=$seed case=$caseIndex must conserve total"
            )
            assertEquals(
                BigDecimal(subtotal).setScale(4),
                result.participants.values.fold(result.unallocatedSubtotal) { sum, allocation ->
                    sum + allocation.subtotalShare
                }.setScale(4),
                "seed=$seed case=$caseIndex must conserve subtotal"
            )
            result.claimAllocations.values.forEach {
                assertNonNegativePayableAmount(it, currency, seed, caseIndex)
            }
            result.participants.values.forEach { allocation ->
                assertNonNegativePayableAmount(allocation.subtotalShare, currency, seed, caseIndex)
                assertNonNegativePayableAmount(allocation.taxShare, currency, seed, caseIndex)
                assertNonNegativePayableAmount(allocation.serviceChargeShare, currency, seed, caseIndex)
                assertNonNegativePayableAmount(allocation.totalOwed, currency, seed, caseIndex)
            }
            assertNonNegativePayableAmount(result.unallocatedSubtotal, currency, seed, caseIndex)
            assertNonNegativePayableAmount(result.unallocatedTax, currency, seed, caseIndex)
            assertNonNegativePayableAmount(result.unallocatedServiceCharge, currency, seed, caseIndex)
            assertNonNegativePayableAmount(result.unallocatedTotal, currency, seed, caseIndex)
            assertEquals(
                unclaimedSubtotal(itemTotals, claims, itemCount, currency),
                result.unallocatedSubtotal,
                "seed=$seed case=$caseIndex must keep unclaimed item basis in the unallocated bucket"
            )
        }
    }

    private fun assertItemSplit(amount: String, participantCount: Int, expected: List<String>) {
        val result = calculate(
            subtotal = amount,
            tax = "0.0000",
            service = "0.0000",
            total = amount,
            itemTotals = listOf(amount),
            participantCount = participantCount,
            claims = (0 until participantCount).map { it to 0 }
        )
        assertEquals(expected, result.claimAllocations.entries.sortedBy { it.key.participantId.toString() }.map { it.value.toPlainString() })
    }

    private fun calculate(
        subtotal: String,
        tax: String,
        service: String,
        total: String,
        itemTotals: List<String>,
        participantCount: Int,
        claims: List<Pair<Int, Int>>,
        currency: SupportedCurrency = SupportedCurrency.MYR
    ): BillAllocationResult {
        val participantIds = (0 until participantCount).map { UUID(0L, it.toLong() + 1) }
        val itemIds = itemTotals.indices.map { UUID(1L, it.toLong() + 1) }
        val joinedBase = Instant.parse("2026-01-01T00:00:00Z")
        return calculator.calculate(
            BillAllocationInput(
                currency = currency,
                subtotal = BigDecimal(subtotal),
                taxAmount = BigDecimal(tax),
                serviceCharge = BigDecimal(service),
                totalAmount = BigDecimal(total),
                items = itemTotals.mapIndexed { index, value -> BillAllocationItem(itemIds[index], BigDecimal(value)) },
                participants = participantIds.mapIndexed { index, id ->
                    BillAllocationParticipant(id, joinedBase.plusSeconds(index.toLong()))
                },
                claims = claims.map { (participant, item) ->
                    BillAllocationClaim(participantIds[participant], itemIds[item])
                }
            )
        )
    }

    private fun remapClaimsForReversedItems(claims: List<Pair<Int, Int>>, itemCount: Int): List<Pair<Int, Int>> =
        claims.map { (participant, item) -> participant to (itemCount - 1 - item) }

    private fun generatedClaims(random: Random, participantCount: Int, itemCount: Int): List<Pair<Int, Int>> {
        val claims = mutableListOf<Pair<Int, Int>>()
        repeat(itemCount) { item ->
            val claimantCount = random.nextInt(0, participantCount + 1)
            val participants = (0 until participantCount).shuffled(random).take(claimantCount)
            participants.forEach { claims += it to item }
            if (participants.isNotEmpty() && random.nextInt(0, 5) == 0) {
                claims += participants.first() to item
            }
        }
        return claims
    }

    private fun randomPositiveAmount(random: Random, currency: SupportedCurrency): String =
        BigDecimal(random.nextLong(1L, 50_000L))
            .movePointLeft(currency.displayScale)
            .setScale(4)
            .toPlainString()

    private fun randomNonNegativeAmount(random: Random, currency: SupportedCurrency): String =
        BigDecimal(random.nextLong(0L, 5_000L))
            .movePointLeft(currency.displayScale)
            .setScale(4)
            .toPlainString()

    private fun unclaimedSubtotal(
        itemTotals: List<String>,
        claims: List<Pair<Int, Int>>,
        itemCount: Int,
        currency: SupportedCurrency
    ): BigDecimal {
        val claimedItems = claims.map { it.second }.toSet()
        return (0 until itemCount)
            .filter { it !in claimedItems }
            .map { BigDecimal(itemTotals[it]).setScale(currency.displayScale, com.duit.financial.FinancialDecimalPolicy.ROUNDING_MODE) }
            .fold(BigDecimal.ZERO.setScale(currency.displayScale), BigDecimal::add)
            .setScale(4)
    }

    private fun assertNonNegativePayableAmount(
        amount: BigDecimal,
        currency: SupportedCurrency,
        seed: Int,
        caseIndex: Int
    ) {
        assertTrue(amount.signum() >= 0, "seed=$seed case=$caseIndex amount $amount must not be negative")
        assertTrue(
            amount.movePointRight(currency.displayScale).stripTrailingZeros().scale() <= 0,
            "seed=$seed case=$caseIndex amount $amount must use ${currency.name} payable units"
        )
    }

    private fun BillParticipantAllocation.exactOwed(): BigDecimal = totalOwed - rounding

    private fun BillAllocationResult.participantTotals(): List<String> =
        participants.entries.sortedBy { it.key.toString() }.map { it.value.totalOwed.toPlainString() }

    private fun BigDecimal.plain(): String = setScale(4).toPlainString()
}
