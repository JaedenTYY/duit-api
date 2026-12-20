package com.duit.review

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class MatchCandidate(
    val id: UUID,
    val source: String,
    val amount: BigDecimal,
    val currency: String,
    val amountMyr: BigDecimal,
    val occurredAt: Instant,
    // Merchant name and description, whichever exist.
    val text: String
)

/**
 * Finds one purchase recorded twice from different places, e.g. a photo receipt and the bank statement line.
 * Rules, not a model: same source is skipped (two RM 12 lunches on one day are both real), amounts must match
 * (within 3% when currencies differ, for card FX spreads), dates within 3 days (statements post late), and shop
 * names must share a word when both have one.
 * shortcut: word overlap stands in for merchant embeddings, which stay off in this build; swap in a similarity score if they are enabled.
 */
object PurchaseMatcher {
    private val WINDOW: Duration = Duration.ofDays(3)
    private val FX_TOLERANCE = BigDecimal("0.03")
    private val NOISE = setOf(
        "sdn", "bhd", "berhad", "enterprise", "ent", "store", "shop", "the", "and", "kl", "my", "mys", "pos",
        "payment", "purchase", "card", "debit", "credit", "visa", "master", "online", "food", "receipt", "order"
    )

    fun isSamePurchase(a: MatchCandidate, b: MatchCandidate): Boolean {
        if (a.id == b.id || a.source == b.source) return false
        val apart = Duration.between(a.occurredAt, b.occurredAt).abs()
        if (apart > WINDOW) return false
        val sameAmount = if (a.currency == b.currency) {
            a.amount.compareTo(b.amount) == 0
        } else {
            val larger = a.amountMyr.max(b.amountMyr)
            larger.signum() > 0 &&
                (a.amountMyr - b.amountMyr).abs().divide(larger, 6, RoundingMode.HALF_UP) <= FX_TOLERANCE
        }
        if (!sameAmount) return false
        val wordsA = words(a.text)
        val wordsB = words(b.text)
        // One side has no shop name (a bare manual entry): only trust an exact same-currency match within a day.
        if (wordsA.isEmpty() || wordsB.isEmpty()) {
            return a.currency == b.currency && apart <= Duration.ofDays(1)
        }
        return wordsA.any { x -> wordsB.any { y -> x == y || (x.length >= 4 && y.startsWith(x)) || (y.length >= 4 && x.startsWith(y)) } }
    }

    /** Pairs, each once, ordered by time. Input may be in any order. */
    fun pairs(candidates: List<MatchCandidate>): List<Pair<MatchCandidate, MatchCandidate>> {
        val sorted = candidates.sortedBy { it.occurredAt }
        val found = mutableListOf<Pair<MatchCandidate, MatchCandidate>>()
        for (i in sorted.indices) {
            var j = i + 1
            while (j < sorted.size && Duration.between(sorted[i].occurredAt, sorted[j].occurredAt) <= WINDOW) {
                if (isSamePurchase(sorted[i], sorted[j])) found += sorted[i] to sorted[j]
                j++
            }
        }
        return found
    }

    internal fun words(text: String): Set<String> =
        text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 && it !in NOISE && !it.all(Char::isDigit) }.toSet()
}

/** Bank-statement wording for money moved rather than spent. */
object TransferWording {
    private val PATTERN = Regex(
        "\\b(duitnow\\s*(trf|transfer)|instant\\s*(trf|transfer)|ibg|fund\\s*(trf|transfer)|trf\\s*to|transfer\\s*(to|from)|" +
            "own\\s*account|credit\\s*card\\s*payment|cc\\s*payment|card\\s*repayment|payment\\s*-?\\s*thank\\s*you)\\b",
        RegexOption.IGNORE_CASE
    )

    fun looksLikeTransfer(text: String): Boolean = PATTERN.containsMatchIn(text)
}
