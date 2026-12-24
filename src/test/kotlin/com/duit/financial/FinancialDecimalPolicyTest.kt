package com.duit.financial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal

class FinancialDecimalPolicyTest {
    @ParameterizedTest
    @ValueSource(strings = ["", " ", "1,000.00", "1e2", "NaN", "Infinity", "+1.00", "-1.00"])
    fun `rejects non-canonical amount syntax`(raw: String) {
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.parseAmount(raw)
        }
    }

    @Test
    fun `accepts exact supported amount representations and surrounding whitespace`() {
        assertEquals(BigDecimal("0.1000"), FinancialDecimalPolicy.parseAmount("0.1"))
        assertEquals(BigDecimal("0.1000"), FinancialDecimalPolicy.parseAmount("0.10"))
        assertEquals(BigDecimal("12.3456"), FinancialDecimalPolicy.parseAmount(" 12.3456 "))
        assertEquals(BigDecimal("99999999.9999"), FinancialDecimalPolicy.parseAmount("99999999.9999"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "0.0000", "1.00000", "99999999.99999", "100000000"])
    fun `rejects invalid amount value scale or bound`(raw: String) {
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.parseAmount(raw)
        }
    }

    @Test
    fun `validates fx direction precision and maximum`() {
        val conversion = FinancialDecimalPolicy.conversion("12.3400", "SGD", "3.456789")
        assertEquals(BigDecimal("12.3400"), conversion.amount)
        assertEquals(BigDecimal("3.456789"), conversion.fxRate)
        assertEquals(BigDecimal("42.6568"), conversion.amountMyr)
        assertEquals(BigDecimal("9999.999999"), FinancialDecimalPolicy.parseFxRate("9999.999999"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.0000000", "10000", "1e2", "1,000"])
    fun `rejects invalid fx rates`(raw: String) {
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.parseFxRate(raw)
        }
    }

    @Test
    fun `canonicalizes omitted MYR rate and rejects explicit non-one rate`() {
        assertEquals(
            FinancialDecimalPolicy.MYR_RATE,
            FinancialDecimalPolicy.conversion("1.0000", "MYR", null).fxRate
        )
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.conversion("1.0000", "MYR", "1.000001")
        }
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.conversion("1.0000", "SGD", null)
        }
    }

    @Test
    fun `every currency in use is accepted, with the decimals its prices are written in`() {
        val known = java.util.Currency.getAvailableCurrencies().associateBy { it.currencyCode }
        // Rupiah prices never use the two decimals it has on paper. Codes newer than this JDK are skipped.
        for (currency in SupportedCurrency.entries - SupportedCurrency.IDR) {
            known[currency.name]?.let { assertEquals(it.defaultFractionDigits, currency.displayScale, currency.name) }
        }
        listOf("JPY", "eur", " kwd ").forEach { SupportedCurrency.parse(it) }
        // Gold, "no currency", a retired currency and a typo.
        listOf("XAU", "XXX", "HRK", "MYT").forEach {
            assertThrows(FinancialValidationException::class.java, { SupportedCurrency.parse(it) }, it)
        }
    }

    @Test
    fun `accepts representable MYR and foreign conversion boundaries`() {
        val myr = FinancialDecimalPolicy.conversion(
            FinancialDecimalPolicy.MAX_AMOUNT,
            SupportedCurrency.MYR,
            FinancialDecimalPolicy.MYR_RATE
        )
        val foreign = FinancialDecimalPolicy.conversion("49999999.9999", "SGD", "2.000000")

        assertEquals(BigDecimal("99999999.9999"), myr.amountMyr)
        assertEquals(BigDecimal("99999999.9998"), foreign.amountMyr)
    }

    @Test
    fun `rejects unrepresentable derived MYR values after the named rounding boundary`() {
        val boundaryError = assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.conversion("50000000.0000", "SGD", "2.000000")
        }
        val maximumOperandsError = assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.conversion(
                FinancialDecimalPolicy.MAX_AMOUNT,
                SupportedCurrency.SGD,
                FinancialDecimalPolicy.MAX_FX_RATE
            )
        }

        assertEquals("amountMyr", boundaryError.field)
        assertEquals("Value exceeds the supported maximum", boundaryError.reason)
        assertEquals("amountMyr", maximumOperandsError.field)
    }

    @Test
    fun `rounds derived line totals once before checking their persisted range`() {
        assertEquals(
            BigDecimal("12.3400"),
            FinancialDecimalPolicy.multiplyAmounts(BigDecimal("2.0000"), BigDecimal("6.1700"), "lineTotal")
        )
        assertEquals(
            BigDecimal("1.0002"),
            FinancialDecimalPolicy.multiplyAmounts(BigDecimal("1.0001"), BigDecimal("1.0001"), "lineTotal")
        )
        val error = assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.multiplyAmounts(
                BigDecimal("10000000.0000"),
                BigDecimal("10.0000"),
                "lineTotal"
            )
        }

        assertEquals("lineTotal", error.field)
        assertEquals("Value exceeds the supported maximum", error.reason)
    }

    @Test
    fun `implements approved zero-baseline percentage semantics`() {
        val zero = FinancialDecimalPolicy.percentageChange(BigDecimal.ZERO, BigDecimal.ZERO)
        assertEquals(BigDecimal("0.0"), zero.percentage)
        assertEquals(FinancialTrend.STABLE, zero.trend)

        val newSpend = FinancialDecimalPolicy.percentageChange(BigDecimal.ONE, BigDecimal.ZERO)
        assertNull(newSpend.percentage)
        assertEquals(FinancialTrend.NEW, newSpend.trend)

        val stopped = FinancialDecimalPolicy.percentageChange(BigDecimal.ZERO, BigDecimal.ONE)
        assertEquals(BigDecimal("-100.0"), stopped.percentage)
        assertEquals(FinancialTrend.DOWN, stopped.trend)
    }

    @Test
    fun `rounds ordinary percentages once with HALF_UP`() {
        assertEquals(
            BigDecimal("18.4"),
            FinancialDecimalPolicy.percentageChange(BigDecimal("248.6"), BigDecimal("210.0")).percentage
        )
        assertEquals(
            BigDecimal("0.1"),
            FinancialDecimalPolicy.percentageChange(BigDecimal("100.05"), BigDecimal("100.00")).percentage
        )
        assertEquals(
            BigDecimal("-50.0"),
            FinancialDecimalPolicy.percentageChange(BigDecimal("0.0001"), BigDecimal("0.0002")).percentage
        )
        assertEquals(
            BigDecimal("100.0"),
            FinancialDecimalPolicy.percentageChange(
                BigDecimal("99999999.9999"),
                BigDecimal("49999999.99995")
            ).percentage
        )
    }

    @Test
    fun `does not assign new meaning to negative legacy percentage baselines`() {
        val legacy = FinancialDecimalPolicy.percentageChange(BigDecimal.ONE, BigDecimal("-1.0000"))

        assertNull(legacy.percentage)
        assertEquals(FinancialTrend.STABLE, legacy.trend)
    }

    @Test
    fun `deterministic decimal boundary matrix preserves accepted values and rejects transport lookalikes`() {
        val acceptedAmounts = listOf("0.0001", "1", "1.0", "1.0000", "99999999.9999")
        val rejectedAmountTransforms = listOf<(String) -> String>(
            { "+$it" },
            { "-$it" },
            { "${it.substringBefore('.')}.00000" },
            { if (it.contains(".")) it.replace(".", ",") else "$it,00" },
            { "$it e0".replace(" ", "") }
        )

        acceptedAmounts.forEach { raw ->
            val parsed = FinancialDecimalPolicy.parseAmount(raw)
            assertEquals(
                BigDecimal(raw).setScale(FinancialDecimalPolicy.AMOUNT_SCALE),
                parsed,
                "$raw should round-trip to the canonical amount scale without changing value"
            )
            rejectedAmountTransforms.forEach { transform ->
                assertThrows(FinancialValidationException::class.java) {
                    FinancialDecimalPolicy.parseAmount(transform(raw))
                }
            }
        }

        (0..FinancialDecimalPolicy.FX_RATE_SCALE).forEach { scale ->
            val raw = if (scale == 0) "1" else "1." + "0".repeat(scale - 1) + "1"
            assertEquals(
                BigDecimal(raw).setScale(FinancialDecimalPolicy.FX_RATE_SCALE),
                FinancialDecimalPolicy.parseFxRate(raw),
                "$raw should be accepted at FX scale $scale"
            )
        }
        assertThrows(FinancialValidationException::class.java) {
            FinancialDecimalPolicy.parseFxRate("1.0000001")
        }
        assertEquals(
            FinancialDecimalPolicy.MYR_RATE,
            FinancialDecimalPolicy.conversion("99999999.9999", "MYR", null).fxRate
        )
    }
}
