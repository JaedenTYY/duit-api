# Merchant categorisation and personal preferences

## Purpose

`merchants` is a global catalogue of canonical merchant identities. Its optional
`merchants.category_id` is a **system baseline**: it can be assigned at initial
merchant creation from a high-confidence global semantic result, by a future
administrator workflow, or by a future offline aggregate process. It is never
a record of an ordinary user's correction.

`user_merchant_category_preferences` holds an explicit choice for one user and
one exact canonical merchant. Its primary key is `(user_id, merchant_id)`, so
two users may choose different categories for the same merchant. Foreign keys
delete preferences when the owning user or merchant is deleted; deleting a
preference never changes a merchant or any transaction.

The forward-only migration is
`V11__create_user_merchant_category_preferences.sql`, after the repaired HST
`V10__create_anomaly_transaction_scores.sql`. Flyway out-of-order execution is
not enabled.

## Resolution order

When a transaction has a canonical merchant, Duit resolves a category in this
order:

1. A category explicitly supplied for the current transaction.
2. The authenticated user's saved preference for that exact merchant.
3. The exact merchant's global system baseline.
4. A high-confidence global semantic-similarity suggestion.
5. No automatic category.

Semantic similarity is global knowledge only. A preference for a similar but
different merchant is never used. Medium confidence remains a suggestion and
low confidence does not automatically categorise a transaction. Semantic
confidence is not a probability of correctness; a user preference is not an
AI prediction.

The vector query considers only global merchants that have both an embedding
and a global `category_id`. When an existing uncategorised merchant needs
semantic fallback, that exact merchant ID is also excluded with a bound query
parameter so it cannot match itself instead of the next usable candidate.
User preferences and user transactions are not inputs to this global query.
The filtered candidate set is ordered with exact cosine similarity rather than
an approximate IVFFlat probe so exclusion cannot hide a valid next-nearest row.

The categorisation API reports provenance as `USER_PREFERENCE`,
`SYSTEM_MERCHANT`, `SEMANTIC_SIMILARITY`, or `NONE`. Similarity is returned only
for an actual vector-similarity result. Personal and system results have no
invented similarity score.

## Learning and correction behaviour

Creating or editing a transaction updates only that transaction's category
snapshot. `rememberMerchantCategory` defaults to `false`. When a user sets it
to `true`, Duit atomically upserts the user's preference with a controlled
source (`TRANSACTION_CREATE`, `TRANSACTION_EDIT`, `RECEIPT_REVIEW`,
`STATEMENT_REVIEW`, `GMAIL_REVIEW`, or `EXPLICIT_API`). Automatic receipt,
statement, and Gmail extraction can use an existing preference but never create
or overwrite one without that explicit review flag.

The transaction and receipt review screens currently expose this opt-in.
Statement and Gmail review keep the backend default of `false` and do not yet
expose a remember-category checkbox.

Historical transaction categories remain snapshots. A later preference change
or deletion only affects future resolution. Existing global merchant categories
and historical transaction categories are deliberately not backfilled: prior
global values may have been affected by the former cross-user mutation, and no
audit trail can reliably prove historical intent. Development/demo data may be
reset only by an explicit environment-specific decision.

## API and isolation

`GET /merchants/categorise?name=...` uses the authenticated user for an exact
known merchant. It does not create a merchant from typed text. Exact personal
or system matches avoid embedding work; unknown or uncategorised names fall
back to the global semantic service.

`PUT /merchants/{merchantId}/category-preference` stores a preference for the
authenticated user only. `DELETE /merchants/{merchantId}/category-preference`
is idempotent for that user and does not affect another user's row, the global
merchant baseline, or transaction history. The API accepts no authoritative
user ID from a client. Merchant and category foreign keys plus service-level
checks reject invalid IDs, and transaction plus remembered-preference writes
share one reactive database transaction.

## Existing data and future work

This phase does not promote user preferences to the global baseline. Any future
aggregate-learning process must be offline, privacy-reviewed, confidence
controlled, and auditable. It must not infer a user's choice from another
user's transaction. Global promotion is not implemented here.

Known limitations: merchant canonicalisation is intentionally simple, and
semantic quality depends on the embedding provider and catalogue coverage.
There is no historical preference reconstruction without a reliable user-action
audit trail.
