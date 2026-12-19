package com.duit.review

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class PurchaseMatcherTest {
    private val day0: Instant = Instant.parse("2026-12-10T12:00:00Z")

    private fun tx(source: String, amount: String, text: String, hours: Long = 0, currency: String = "MYR", myr: String = amount) =
        MatchCandidate(UUID.randomUUID(), source, BigDecimal(amount), currency, BigDecimal(myr), day0.plusSeconds(hours * 3600), text)

    // Labelled synthetic pairs: (a, b, isTheSamePurchase). Built to look like real Malaysian statement and receipt text.
    private val labelled = listOf(
        Triple(tx("receipt", "23.50", "Grab"), tx("statement", "23.50", "GRAB*FOOD KL", 30), true),
        Triple(tx("gmail", "23.50", "Grab"), tx("receipt", "23.50", "GrabFood", -4), true),
        Triple(tx("receipt", "84.10", "Ikan Bakar Pak Din"), tx("statement", "84.10", "IKAN BAKAR PAK DIN SDN BHD", 48), true),
        Triple(tx("gmail", "129.00", "Shopee"), tx("statement", "129.00", "SHOPEE MALAYSIA", 72), true),
        Triple(tx("receipt", "45.20", "Tealive Bangsar"), tx("statement", "45.20", "TEALIVE BANGSAR SOUTH", 20), true),
        Triple(tx("manual", "12.00", ""), tx("receipt", "12.00", "Mamak Corner", 2), true),
        Triple(tx("gmail", "59.90", "Netflix"), tx("statement", "59.90", "NETFLIX.COM", 24), true),
        Triple(tx("receipt", "310.00", "Aeon Big"), tx("statement", "310.00", "AEON BIG MID VALLEY", 40), true),
        Triple(tx("gmail", "20.00", "Spotify", currency = "USD", myr = "94.00"), tx("statement", "95.40", "SPOTIFY P2F3", 36), true),
        Triple(tx("gmail", "48.00", "Agoda", currency = "SGD", myr = "160.80"), tx("statement", "163.20", "AGODA.COM", 60), true),
        Triple(tx("receipt", "17.80", "Starbucks"), tx("gmail", "17.80", "Starbucks Rewards", 1), true),
        Triple(tx("manual", "250.00", "TNB"), tx("statement", "250.00", "TNB BILL JOMPAY", 50), true),
        Triple(tx("receipt", "66.40", "Kenny Rogers"), tx("statement", "66.40", "KENNY ROGERS ROASTERS", 70), true),
        Triple(tx("gmail", "35.00", "AirAsia"), tx("statement", "35.00", "AIRASIA BERHAD", 80), false), // 80 h: outside the 3-day window
        // Different purchases that look alike.
        Triple(tx("receipt", "12.00", "Mamak Corner"), tx("receipt", "12.00", "Mamak Corner", 3), false), // same source: two real meals
        Triple(tx("receipt", "23.50", "Grab"), tx("statement", "23.50", "MCDONALDS", 10), false),
        Triple(tx("gmail", "129.00", "Shopee"), tx("statement", "129.00", "LAZADA", 20), false),
        Triple(tx("receipt", "45.20", "Tealive"), tx("statement", "45.30", "TEALIVE", 5), false),
        Triple(tx("manual", "12.00", ""), tx("statement", "12.00", "PETRONAS", 40), false), // no name, more than a day apart
        Triple(tx("gmail", "59.90", "Netflix"), tx("statement", "59.90", "NETFLIX.COM", 24 * 31), false), // next month's charge
        Triple(tx("receipt", "8.50", "Family Mart"), tx("statement", "8.50", "7-ELEVEN", 2), false),
        Triple(tx("gmail", "20.00", "Spotify", currency = "USD", myr = "94.00"), tx("statement", "110.00", "SPOTIFY", 30), false),
        Triple(tx("receipt", "15.00", "Starbucks"), tx("gmail", "15.00", "Zus Coffee", 1), false),
        Triple(tx("statement", "100.00", "DUITNOW TRF ALEX"), tx("manual", "100.00", "Dinner", 2), false),
        Triple(tx("receipt", "33.00", "Sushi King"), tx("statement", "33.00", "SUSHI KING", 4 * 24 + 1), false),
        Triple(tx("gmail", "9.90", "Grab"), tx("statement", "9.90", "GRAB RIDES", 2), true),
        Triple(tx("receipt", "9.90", "Grab"), tx("statement", "9.90", "TOUCH N GO", 2), false)
    )

    @Test
    fun `labelled synthetic pairs keep wrong merges rare`() {
        var truePositive = 0
        var falsePositive = 0
        var falseNegative = 0
        labelled.forEach { (a, b, same) ->
            val predicted = PurchaseMatcher.isSamePurchase(a, b)
            assertThat(PurchaseMatcher.isSamePurchase(b, a)).describedAs("order must not matter").isEqualTo(predicted)
            when {
                predicted && same -> truePositive++
                predicted && !same -> falsePositive++
                !predicted && same -> falseNegative++
            }
        }
        val negatives = labelled.count { !it.third }
        val precision = truePositive.toDouble() / (truePositive + falsePositive)
        val recall = truePositive.toDouble() / (truePositive + falseNegative)
        val wrongMergeRate = falsePositive.toDouble() / negatives
        println("PurchaseMatcher on ${labelled.size} labelled pairs: precision=%.3f recall=%.3f wrong-merge rate=%.3f"
            .format(precision, recall, wrongMergeRate))
        assertThat(precision).isGreaterThanOrEqualTo(0.95)
        assertThat(recall).isGreaterThanOrEqualTo(0.85)
        assertThat(wrongMergeRate).isLessThanOrEqualTo(0.05)
    }

    @Test
    fun `pairs finds each match once in any input order`() {
        val receipt = tx("receipt", "23.50", "Grab")
        val statement = tx("statement", "23.50", "GRAB*FOOD", 30)
        val other = tx("statement", "11.00", "PETRONAS", 10)
        assertThat(PurchaseMatcher.pairs(listOf(statement, other, receipt))).containsExactly(receipt to statement)
    }

    @Test
    fun `transfer wording is spotted but shop payments are not`() {
        assertThat(TransferWording.looksLikeTransfer("DUITNOW TRF ALEX TAN")).isTrue()
        assertThat(TransferWording.looksLikeTransfer("IBG TRANSFER TO SAVINGS")).isTrue()
        assertThat(TransferWording.looksLikeTransfer("PAYMENT - THANK YOU")).isTrue()
        assertThat(TransferWording.looksLikeTransfer("Credit card payment")).isTrue()
        assertThat(TransferWording.looksLikeTransfer("DUITNOW QR TEALIVE")).isFalse()
        assertThat(TransferWording.looksLikeTransfer("GRAB*FOOD")).isFalse()
        assertThat(TransferWording.looksLikeTransfer("TNB BILL JOMPAY")).isFalse()
    }
}
