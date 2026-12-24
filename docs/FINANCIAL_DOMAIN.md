# Duit financial domain

This document defines the financial invariants implemented by Phase 2 Item 1. It is deliberately narrower than a general accounting ledger.

## Transaction meaning

A Duit transaction is a positive expense magnitude. Newly accepted transactions require both `amount > 0` and `amountMyr > 0`. Income, refunds, reversals and transfers are not first-class transaction types. Category names such as Salary, Investment or Transfer do not change transaction direction.

Bank-statement debit rows can be imported as expenses. Credit rows remain visible for review but are not importable, and the backend rejects any confirmation containing a credit row.

## Exact decimal values

Authoritative monetary request values are plain decimal strings. Surrounding whitespace is normalized. Signs, exponent notation, grouping commas, blank values, NaN and Infinity are rejected.

| Value | Maximum scale | Maximum | Additional rule |
|---|---:|---:|---|
| Transaction/receipt amount | 4 | `99,999,999.9999` | Must be greater than zero |
| Nonnegative receipt component | 4 | `99,999,999.9999` | Zero is permitted |
| FX rate | 6 | `9,999.999999` | Must be greater than zero |

Input with excess precision is rejected rather than rounded. Calculations retain exact `BigDecimal` values until a named boundary. Monetary conversion and presentation boundaries use `RoundingMode.HALF_UP`.

Derived values have a separate persistence invariant. The exact intermediate is rounded once to scale 4 with `HALF_UP`, then the rounded result must be between zero and `99,999,999.9999` (strictly greater than zero where the domain value is an expense). This check applies to converted MYR amounts, receipt/bill item line totals, and fallback bill subtotals before any `NUMERIC(12,4)` write. Individually valid operands do not guarantee that their product or sum is representable.

## Currency and FX

Duit accepts the 155 currencies people still pay with (ISO 4217, December 2026). Codes for metals, funds and testing are left out. `SupportedCurrency` is the list.

| Display decimals | Currencies |
|---:|---|
| 0 | BIF, CLP, DJF, GNF, IDR, ISK, JPY, KMF, KRW, PYG, RWF, UGX, VND, VUV, XAF, XOF, XPF |
| 3 | BHD, IQD, JOD, KWD, LYD, OMR, TND |
| 2 | All others |

IDR has two decimals in ISO 4217, but prices in Indonesia do not use them.

MYR is the sole reporting currency. `users.preferred_currency` does not change reporting in this phase.

`fxRate` means MYR per one unit of transaction currency:

```text
storedAmountMyr = (storedAmount × storedFxRate).setScale(4, HALF_UP)
```

The operands are validated and normalized before conversion. MYR uses the canonical rate `1.000000`; an explicitly supplied non-one MYR rate is rejected. Changing from MYR to a foreign currency or between foreign currencies requires a new rate. Changing to MYR uses the canonical rate.

The person types the rate; Duit does not look rates up. A rate keeps six decimals, so the ringgit value of a very low-value currency is approximate.

After conversion, `storedAmountMyr` must also be positive and no greater than `99,999,999.9999`. An otherwise valid amount/rate pair is rejected with controlled financial validation when its rounded MYR result falls outside that persisted range.

## Receipts

The user-confirmed receipt total is authoritative. A difference between components and the total can produce a review warning, but component arithmetic never overwrites the confirmed total. Missing, zero, negative, over-scale or over-range totals cannot be confirmed as expenses. Provider output is validated through the same amount, quantity and currency policy before persistence. Each quantity/unit-price product is rounded once and range-checked before receipt-item persistence; split-bill creation also range-checks its fallback sum before bill persistence.

Exact equality between subtotal, tax, service charge, discount and total is not required because real receipts contain line rounding, promotions, tax-included pricing and other adjustments.

## Comparisons

Public week-over-week percentages are calculated with `BigDecimal` and rounded once to one decimal using `HALF_UP`.

| Previous | Current | Percentage | Direction |
|---:|---:|---:|---|
| 0 | 0 | `0.0` | `STABLE` |
| 0 | positive | `null` | `NEW` |
| positive | 0 | `-100.0` | `DOWN` |

Negative legacy baselines are not assigned a new business meaning. New expense inputs cannot create them.

## Reporting time

Transaction timestamps remain UTC `Instant` values in the API and PostgreSQL `TIMESTAMPTZ` values in storage. Financial calendar reporting uses `Asia/Kuala_Lumpur`. Weekly and monthly queries use half-open intervals: `[startInclusive, endExclusive)`.

## Compatibility boundaries

This phase is forward-only. It does not rewrite historical transactions, backfill previously imported statement credits, or regenerate persisted insight JSON. Existing historical negative values retain their stored representation. Any future reconciliation requires a separate data-integrity plan.

Split-bill allocation and remainder semantics are unchanged. Phase 2 Item 3 owns claim allocation, participant reconciliation and exact total preservation.

Duit does not claim full accounting-ledger, tax, accounting-compliance or payment-processing support.
