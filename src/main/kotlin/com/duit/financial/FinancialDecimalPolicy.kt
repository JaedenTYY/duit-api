package com.duit.financial

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import java.math.BigDecimal
import java.math.RoundingMode

/** Every currency people still pay with (ISO 4217, December 2026), and how many decimals its prices are shown with. */
enum class SupportedCurrency(val displayScale: Int = 2) {
    // IDR has two decimals on paper, but no price in Indonesia uses them.
    MYR, SGD, IDR(0), USD, THB,

    AED, AFN, ALL, AMD, AOA, ARS, AUD, AWG, AZN, BAM, BBD, BDT, BMD, BND, BOB, BRL, BSD, BTN, BWP, BYN, BZD, CAD,
    CDF, CHF, CNY, COP, CRC, CUP, CVE, CZK, DKK, DOP, DZD, EGP, ERN, ETB, EUR, FJD, FKP, GBP, GEL, GHS, GIP, GMD,
    GTQ, GYD, HKD, HNL, HTG, HUF, ILS, INR, IRR, JMD, KES, KGS, KHR, KPW, KYD, KZT, LAK, LBP, LKR, LRD, LSL, MAD,
    MDL, MGA, MKD, MMK, MNT, MOP, MRU, MUR, MVR, MWK, MXN, MZN, NAD, NGN, NIO, NOK, NPR, NZD, PAB, PEN, PGK, PHP,
    PKR, PLN, QAR, RON, RSD, RUB, SAR, SBD, SCR, SDG, SEK, SHP, SLE, SOS, SRD, SSP, STN, SVC, SYP, SZL, TJS, TMT,
    TOP, TRY, TTD, TWD, TZS, UAH, UYU, UZS, VED, VES, WST, XCD, XCG, YER, ZAR, ZMW, ZWG,

    BIF(0), CLP(0), DJF(0), GNF(0), ISK(0), JPY(0), KMF(0), KRW(0), PYG(0), RWF(0), UGX(0), VND(0), VUV(0), XAF(0),
    XOF(0), XPF(0),

    BHD(3), IQD(3), JOD(3), KWD(3), LYD(3), OMR(3), TND(3);

    companion object {
        fun parse(raw: String, field: String = "currency"): SupportedCurrency {
            val normalized = raw.trim().uppercase()
            return entries.firstOrNull { it.name == normalized }
                ?: throw FinancialValidationException(field, "Unsupported currency")
        }
    }
}

data class ValidatedConversion(
    val amount: BigDecimal,
    val currency: SupportedCurrency,
    val fxRate: BigDecimal,
    val amountMyr: BigDecimal
)

enum class FinancialTrend { UP, DOWN, STABLE, NEW }

data class PercentageChange(
    val percentage: BigDecimal?,
    val trend: FinancialTrend
)

class FinancialValidationException(
    val field: String,
    val reason: String
) : RuntimeException("$field: $reason")

class StrictDecimalStringDeserializer : JsonDeserializer<String>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): String {
        if (parser.currentToken != JsonToken.VALUE_STRING) {
            return context.handleUnexpectedToken(
                String::class.java,
                parser
            ) as String
        }
        return parser.text
    }
}

object FinancialDecimalPolicy {
    const val AMOUNT_SCALE = 4
    const val FX_RATE_SCALE = 6
    const val PERCENTAGE_SCALE = 1
    val ROUNDING_MODE: RoundingMode = RoundingMode.HALF_UP
    val MAX_AMOUNT: BigDecimal = BigDecimal("99999999.9999")
    val MAX_FX_RATE: BigDecimal = BigDecimal("9999.999999")
    val MYR_RATE: BigDecimal = BigDecimal("1.000000")

    private val decimalSyntax = Regex("^[0-9]+(?:\\.[0-9]+)?$")

    fun parseAmount(raw: String, field: String = "amount"): BigDecimal =
        parseDecimal(raw, field, AMOUNT_SCALE, MAX_AMOUNT, positive = true)
            .setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)

    fun validateAmount(value: BigDecimal, field: String = "amount"): BigDecimal =
        validateDecimal(value, field, AMOUNT_SCALE, MAX_AMOUNT, positive = true)
            .setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)

    fun validateNonNegativeAmount(value: BigDecimal, field: String): BigDecimal =
        validateDecimal(value, field, AMOUNT_SCALE, MAX_AMOUNT, positive = false)
            .setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)

    fun validateQuantity(value: BigDecimal, field: String = "quantity"): BigDecimal =
        validateDecimal(value, field, AMOUNT_SCALE, MAX_AMOUNT, positive = true)
            .setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)

    fun parseFxRate(raw: String, field: String = "fxRate"): BigDecimal =
        parseDecimal(raw, field, FX_RATE_SCALE, MAX_FX_RATE, positive = true)
            .setScale(FX_RATE_SCALE, RoundingMode.UNNECESSARY)

    fun validateFxRate(value: BigDecimal, field: String = "fxRate"): BigDecimal =
        validateDecimal(value, field, FX_RATE_SCALE, MAX_FX_RATE, positive = true)
            .setScale(FX_RATE_SCALE, RoundingMode.UNNECESSARY)

    fun conversion(amountRaw: String, currencyRaw: String, fxRateRaw: String?): ValidatedConversion {
        val amount = parseAmount(amountRaw)
        val currency = SupportedCurrency.parse(currencyRaw)
        val rate = rateFor(currency, fxRateRaw)
        return conversion(amount, currency, rate)
    }

    fun conversion(amount: BigDecimal, currency: SupportedCurrency, fxRate: BigDecimal): ValidatedConversion {
        val normalizedAmount = validateAmount(amount)
        val normalizedRate = validateFxRate(fxRate)
        if (currency == SupportedCurrency.MYR && normalizedRate.compareTo(MYR_RATE) != 0) {
            throw FinancialValidationException("fxRate", "MYR exchange rate must be 1.000000")
        }
        return ValidatedConversion(
            amount = normalizedAmount,
            currency = currency,
            fxRate = normalizedRate,
            amountMyr = deriveAmountMyr(normalizedAmount, normalizedRate)
        )
    }

    fun deriveAmountMyr(amount: BigDecimal, fxRate: BigDecimal): BigDecimal =
        roundDerivedAmount(
            value = amount.multiply(fxRate),
            field = "amountMyr",
            positive = true
        )

    fun multiplyAmounts(left: BigDecimal, right: BigDecimal, field: String): BigDecimal =
        roundDerivedAmount(
            value = left.multiply(right),
            field = field,
            positive = false
        )

    fun sumAmounts(values: Iterable<BigDecimal>, field: String): BigDecimal =
        roundDerivedAmount(
            value = values.fold(BigDecimal.ZERO, BigDecimal::add),
            field = field,
            positive = false
        )

    fun rateFor(currency: SupportedCurrency, fxRateRaw: String?): BigDecimal {
        if (currency == SupportedCurrency.MYR) {
            if (fxRateRaw == null) return MYR_RATE
            val supplied = parseFxRate(fxRateRaw)
            if (supplied.compareTo(MYR_RATE) != 0) {
                throw FinancialValidationException("fxRate", "MYR exchange rate must be 1.000000")
            }
            return MYR_RATE
        }
        return fxRateRaw?.let(::parseFxRate)
            ?: throw FinancialValidationException("fxRate", "Exchange rate is required for non-MYR currencies")
    }

    fun percentageChange(current: BigDecimal, previous: BigDecimal): PercentageChange {
        if (current.signum() < 0 || previous.signum() < 0) {
            return PercentageChange(null, FinancialTrend.STABLE)
        }
        if (previous.signum() == 0) {
            return if (current.signum() == 0) {
                PercentageChange(BigDecimal("0.0"), FinancialTrend.STABLE)
            } else {
                PercentageChange(null, FinancialTrend.NEW)
            }
        }
        val percentage = current.subtract(previous)
            .multiply(BigDecimal("100"))
            .divide(previous, PERCENTAGE_SCALE, ROUNDING_MODE)
        val trend = when {
            percentage > BigDecimal("5.0") -> FinancialTrend.UP
            percentage < BigDecimal("-5.0") -> FinancialTrend.DOWN
            else -> FinancialTrend.STABLE
        }
        return PercentageChange(percentage, trend)
    }

    fun percentageOf(part: BigDecimal, whole: BigDecimal): BigDecimal =
        if (part.signum() < 0 || whole.signum() <= 0) {
            BigDecimal("0.0")
        } else {
            part.multiply(BigDecimal("100")).divide(whole, PERCENTAGE_SCALE, ROUNDING_MODE)
        }

    private fun roundDerivedAmount(value: BigDecimal, field: String, positive: Boolean): BigDecimal {
        val rounded = value.setScale(AMOUNT_SCALE, ROUNDING_MODE)
        return validateDecimal(
            value = rounded,
            field = field,
            maximumScale = AMOUNT_SCALE,
            maximum = MAX_AMOUNT,
            positive = positive
        ).setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)
    }

    private fun parseDecimal(
        raw: String,
        field: String,
        maximumScale: Int,
        maximum: BigDecimal,
        positive: Boolean
    ): BigDecimal {
        val normalized = raw.trim()
        if (normalized.isEmpty()) throw FinancialValidationException(field, "Value is required")
        if (!decimalSyntax.matches(normalized)) {
            throw FinancialValidationException(field, "Use plain decimal notation without signs or separators")
        }
        return validateDecimal(BigDecimal(normalized), field, maximumScale, maximum, positive)
    }

    private fun validateDecimal(
        value: BigDecimal,
        field: String,
        maximumScale: Int,
        maximum: BigDecimal,
        positive: Boolean
    ): BigDecimal {
        if (value.scale() > maximumScale) {
            throw FinancialValidationException(field, "Maximum scale is $maximumScale decimal places")
        }
        if (positive && value.signum() <= 0) {
            throw FinancialValidationException(field, "Value must be greater than zero")
        }
        if (!positive && value.signum() < 0) {
            throw FinancialValidationException(field, "Value must not be negative")
        }
        if (value > maximum) {
            throw FinancialValidationException(field, "Value exceeds the supported maximum")
        }
        return value
    }
}
