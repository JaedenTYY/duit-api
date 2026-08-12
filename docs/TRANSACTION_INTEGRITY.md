# Transaction and data integrity

Duit targets an **effectively-once business effect**, not distributed
exactly-once delivery. PostgreSQL uniqueness, short transactions, conditional
state changes, and durable source identities make retries safe within the
boundaries below.

## Manual creation and retry

`POST /transactions` requires an `Idempotency-Key` of 1–128 ASCII characters
matching `[A-Za-z0-9._:-]+`. The client creates one UUID for one logical
submission and reuses it after authentication replay, ambiguous transport
failure, or `ERR_IDEMPOTENCY_IN_PROGRESS_409`. An intentional second expense,
including a financially identical one, uses a new key.

The raw key is never persisted or logged. Duit stores its lowercase SHA-256
hash under `(user_id, operation, key_hash)` for operation
`transaction.create.v1`. A versioned, length-prefixed fixed-field fingerprint
is built after Item 1 financial and merchant normalization. It binds normalized
amount, currency, canonical FX, merchant semantics, category, description,
canonical `Instant`, preference choice, and operation version. JSON order,
authentication data, raw headers, and correlation IDs are excluded.

Acquisition and creation share one PostgreSQL transaction. A unique key
arbitrates claimants. A waiter blocks for at most two seconds: owner commit
causes successful response replay; owner rollback allows acquisition; timeout
returns a 409 with bounded `Retry-After`. A live key with different semantics
returns `ERR_IDEMPOTENCY_CONFLICT_409`. Validation 4xx and unexpected failures
do not commit idempotency records.

Records expire after 24 hours and are reclaimable during acquisition even when
cleanup has not run. Cleanup deletes bounded batches of 500. Stored response
data is limited to the successful transaction response and 16 KiB. Every
replay receives a fresh API envelope and request ID.

## Revisions and Timescale partition moves

Transactions expose a persistent `version`, initially zero. PATCH supplies
`expectedVersion`; DELETE supplies it as a query parameter. Owner-scoped writes
lock and compare the revision, then increment atomically. Stale mutations return
`ERR_TX_STALE_409`; missing and cross-user resources keep non-disclosing
not-found behavior. DELETE is idempotent and returns 204 for an absent row.

`occurred_at` is the TimescaleDB partition key. Timescale cannot move a row to a
different chunk with an ordinary UPDATE. When the instant changes, Duit locks
the current revision and atomically:

1. inserts the new partition row with the same ID and incremented version;
2. relinks exact owner-aware anomaly, receipt, statement, and Gmail composite
   relationships to `(id, new_occurred_at, user_id)`;
3. deletes the old partition row.

The schema FKs also use `ON UPDATE CASCADE`. Editing does not run HST learning
again; scores and alerts remain creation-time snapshots.

## Source provenance and terminal deletion

Forward sources are `manual`, `receipt`, `statement`, and `gmail`. Ambiguous
historical `import` values remain unchanged. Source records carry transaction
partition identity and owner-aware composite FKs reject cross-user links.

Before source-backed transaction deletion, the exact source changes to
`transaction_deleted` and clears its live reference in the same transaction.
It is never reset to pending and no replacement is inferred. Receipt items
follow their parent relationship. Statement and Gmail sources stay terminal,
preventing automatic re-import. Derived anomaly score/alert rows cascade away;
the HST model is not reverse-trained, a documented residual limitation.

### Receipt identity

SHA-256 of original image bytes is source metadata; raw images are not retained
solely for deduplication. Exact re-upload may create another pending extraction
and returns a warning. A partial unique invariant allows at most one confirmed
or transaction-deleted extraction per `(user, image_hash)`. Confirmation locks
the extraction: pending creates once, confirmed replays, and discarded or
transaction-deleted conflicts. OCR/AI work occurs before the short atomic
extraction-plus-items persistence transaction.

### Statement identity

Exact file identity remains `(user_id, file_hash)`. Row identity is
`(upload_id, source_row_index)`; `row_hash` is only a review signal. Therefore
two identical financial lines survive as distinct occurrences. Confirmation
locks the upload/rows, validates the whole selection, and commits all rows or
none. Credits remain unsupported. Collapsed historical rows are not invented.

### Gmail identity and disconnect

`(user_id, gmail_message_id)` is the provider identity. Each short persistence
transaction locks the connection, confirms connected state, and inserts. A
disconnect takes the same lock before changing state; provider calls never run
while it is held.

Disconnect with extraction deletion removes user-visible provider and financial
content but retains a minimal tombstone: user ID, Gmail message ID, reason, and
timestamp. No subject, body, merchant, amount, receipt, or credential is kept.
This prevents silent replay. Full account deletion cascades tombstones. Item 2
adds no restore UI.

## Relational and transition guarantees

- Bill claims carry `bill_id`; composite FKs require participant and item to
  belong to that bill. Allocation/remainder behavior is unchanged.
- A bill payment profile must belong to its owner. Deleting a profile preserves
  existing behavior by clearing only the bill reference.
- At most one default profile exists per user. Mutations lock the user, clear
  the prior default, and set the selected profile; a partial unique index is the
  backstop.
- Account deletion locks the user row at the beginning of its database graph.
  FK checks serialize child writes against it, while the Phase 1 Redis marker
  continues rejecting authenticated work.
- Anomaly resolution conditionally changes `pending` to confirmed or dismissed.
  Same-decision retries replay; the opposite decision conflicts; dismissal
  feedback is applied only by the winner.

## Privacy, backup, and metrics

Idempotency rows are 24-hour user-associated operational metadata and cascade
on account deletion. The bounded response duplicates the transaction and is not
exported as a separate user object. Receipt hashes and Gmail tombstones are
source identity metadata; full account deletion removes them. Live metadata is
included in PostgreSQL backups and restore drills.

Metrics use bounded labels such as operation, outcome, resource, source, and
invariant. They never label user/resource IDs, merchant, amount, idempotency
key/hash, request hash, or Gmail ID.

## Deployment preflight and history

Before V11.1 is applied to any target, run
`scripts/preflight-transaction-integrity.sql` against that exact database and
archive the JSON result. Owner/link/default/cross-bill D-class counts must be
zero. A nonzero result blocks deployment; never choose, merge, move, or delete a
row by guesswork.

The migration only backfills metadata from exact key relationships. It does not
merge transactions, use financial similarity, reconstruct statement rows,
reinterpret credits, rewrite amounts, or regenerate insights. Historical image
hashes remain null because original bytes are not inferred.
