# Privacy and data lifecycle

Phase 2 integrity metadata is documented in
[`TRANSACTION_INTEGRITY.md`](TRANSACTION_INTEGRITY.md). The 24-hour hashed
idempotency records, receipt image hashes, and privacy-minimal Gmail source
tombstones are user-associated technical metadata. They cascade on full account
deletion. Gmail tombstones intentionally survive only the narrower "disconnect
and delete extractions" action to prevent provider replay.

## Scope and claims

This document records the behavior implemented in Duit's database schema
(through V30) and current application code. The controls mapped to each PDPA
principle are in [`PDPA_IMPLEMENTATION.md`](PDPA_IMPLEMENTATION.md). It is an engineering inventory and
operations guide. It is not a claim of GDPR or Malaysian PDPA compliance, a
legal right-to-erasure certification, or regulatory approval. Account deletion
does not synchronously erase infrastructure backups or copies retained by an
external provider under that provider's terms.

## Verified data inventory and ownership

| Data | Owning path | Lifecycle |
|---|---|---|
| Account | `users.id` | Explicit account deletion |
| Transactions | `transactions.user_id` | Account deletion; source of truth remains PostgreSQL |
| Insights | `insights.user_id` | Account deletion |
| Anomaly alerts and scores | `anomaly_alerts.user_id`, `anomaly_transaction_scores.user_id` | Account deletion |
| Receipt extraction | `receipt_extractions.user_id`; `receipt_items.receipt_extraction_id` | Account deletion; item rows cascade from extraction |
| Bill split | `bills.owner_user_id`; items, participants, claims through the bill | Explicit bill deletion where supported or account deletion; expiry restricts guest access but does not erase owner history |
| Payment QR profile | `payment_qr_profiles.user_id` | Account deletion; payload/image reference is sensitive configuration, not a generated payment instruction. Shown on someone else's bill only after its owner says yes (`bills.payer_qr_user_id`) |
| QR of a payer without an account | `bill_payer_qrs`, through the bill (V26) | Added by the bill's owner for that bill only. Deleted within the hour after the guest link ends, or sooner when it is taken off, another payer is chosen, the payer answers from their own account, or the bill or its owner's account is deleted. Not in the owner's export: it is the friend's, not theirs |
| Anomaly model | `anomaly_models.user_id` | Account deletion; serialized state is never exported |
| Statement import | `statement_uploads.user_id`; rows through the upload | User upload deletion or account deletion |
| Gmail connection | `gmail_connections.user_id` | Disconnect clears the encrypted refresh token; account deletion removes the row |
| Gmail extraction | `email_extractions.user_id` | Optional exact-origin deletion on disconnect or account deletion |
| Merchant preference | `user_merchant_category_preferences.user_id` | Account deletion; referenced merchant/category rows remain shared |
| Terms acceptance and Privacy Notice acknowledgement | `user_legal_acceptances.user_id` | Append-only while the account exists; account deletion |
| Optional permission history | `user_consent_events.user_id` | Append-only while the account exists, withdrawals included; account deletion |

`legal_documents` holds published versions, not personal data. `categories`, `merchants`, global embeddings, and system baselines are shared
catalogue data. Deleting one account never deletes or mutates them. Merchant
preferences are personal rows, but their referenced catalogue entries are not.

The schema has unconstrained transaction-reference columns in
`receipt_extractions.transaction_id`, `receipt_items.transaction_id`,
`statement_rows.transaction_id`, and `email_extractions.transaction_id`.
Deletion therefore removes the user's receipt parent records before
transactions, and the user row then cascades through statement and Gmail
parents before commit. No ownership is inferred from merchant name, amount,
description, sender, or other ambiguous text.

## Personal data export

`POST /privacy/export` requires a bearer access token, an approved exact
Origin or Referer, a valid CSRF token, and the current password. The Redis
limiter runs before BCrypt and archive work. Password DTOs redact their
`toString`, and the password is not logged, persisted, measured, placed in a
Redis identity, broadcast, or automatically retried.

The response is a real UTF-8 ZIP with a neutral
`duit-personal-data.zip` filename and `Cache-Control: no-store`,
`Pragma: no-cache`, and `X-Content-Type-Options: nosniff`. Its explicit
allowlist is:

| Entry | Included fields |
|---|---|
| `manifest.json` | Schema version, UTC generation time, application version/commit, files, counts, interpretation notes, exclusions |
| `profile.json` | ID, email, full name, preferred currency, active state, created/updated times |
| `transactions.csv` | Exact monetary values, currency, MYR value/rate, merchant/category display values, description, source, occurred/created times |
| `receipts.json` | Receipt ID, status, confidence, structured extraction, legacy raw OCR text when present, created time |
| `receipt-items.json` | Item ID, receipt-extraction relationship ID, name, exact quantity/prices and created time |
| `statement-imports.json` | Upload ID, filename, status, created and confirmed times |
| `statement-rows.json` | Row/upload relationship IDs, amount, currency, direction, merchant/description, suggested category display value, confidence, row state and timestamps |
| `gmail.json` | Safe connection metadata and extraction business records; never the encrypted OAuth token |
| `bills.json` | Bill ID, financial totals, status, who paid (participant ID), expiry and timestamps; never share/participant tokens |
| `bill-items.json` | Item/bill relationship IDs, name, exact quantity/prices, number of shares and created time |
| `bill-participants.json` | Participant/bill relationship IDs, display name, exact allocations, paid state and timestamps; never participant tokens |
| `bill-item-claims.json` | Claim, bill, participant and item relationship IDs, shares taken, exact allocated amount and selection time |
| `split-groups.json` | Group ID, name, status, currency, exchange rate and timestamps; never the group share token |
| `split-group-members.json` | Member/group relationship IDs, display name, owner flag and join time; never member tokens |
| `split-group-payments.json` | Payment/group relationship IDs, who paid whom (member IDs), exact amount and time |
| `insights.json` | Persisted content and period metadata |
| `anomaly-data.json` | User-facing score results with threshold, decision, cold-start, algorithm/version, title, explanation, processing and linked alert state; plus allowlisted legacy alert score/threshold/status/timestamp records |
| `merchant-preferences.json` | Merchant/category display values, source and timestamps |
| `payment-qr-profiles.json` | V1–V11 provider/display/image/payload/default/timestamp fields |
| `privacy-activity.json` | Terms acceptances, Privacy Notice acknowledgements, permissions given and withdrawn, with version and time |

The archive excludes password hashes, access/refresh tokens and digests, OAuth
credentials, CSRF values, Redis keys, provider secrets, bill access tokens,
internal anomaly feature snapshots, and serialized anomaly-model state. DTO
allowlists and selected SQL columns are used instead of entity serialization. CSV text beginning with `=`, `+`, `-`,
`@`, tab, or carriage return is prefixed to prevent spreadsheet formula
interpretation.

The manifest schema version is 3 (3 added `privacy-activity.json`). Transactions use cursor pagination ordered
by `(occurred_at, id)`. Other ordered queries use an R2DBC fetch size. Receipt,
statement and bill children are separate relationship-ID entries rather than
per-parent `jsonb_agg` values, so every row is serialized sequentially without
an unbounded nested collection. ZIP and filesystem operations run on
`boundedElastic` because the JDK ZIP API is blocking.

Defaults are a 500-row page/fetch size, 64 KiB download buffer, 500 MiB maximum
compressed ZIP size, one concurrent export per user, one concurrent export
globally, a 24-hour stale age, and hourly distributed cleanup. Files use a platform-generated random name
under `PRIVACY_EXPORT_ROOT`, owner-only permissions where POSIX permissions are
available, normalized owner-controlled paths, and no symlink traversal.
The user and global concurrency leases remain owned from password verification
through archive generation, response streaming and awaited archive cleanup.
Creation failure, writing failure, open/stream failure, successful completion,
client cancellation, and controlled shutdown all invoke owned cleanup without
detached subscriptions. A deletion failure emits only a generic log and the
low-cardinality `duit_privacy_export_cleanup_failures_total` metric, removes the
file from the active registry, and leaves it eligible for stale-cleanup retry.
Scheduled cleanup only matches regular `duit-privacy-*.zip` files directly
under the configured root; it never recursively empties that directory. The same
hourly run deletes the QRs in `bill_payer_qrs` whose split has ended. It never
deletes bills or other PostgreSQL records.

## Account deletion state machine

`POST /privacy/delete-account` requires the same bearer, CSRF, exact-origin,
rate-limit, and password boundaries as export plus the exact phrase
`DELETE MY ACCOUNT`.

1. Validate the phrase, then verify the current password after the early
   user/IP limiter.
2. Acquire an HMAC-keyed per-user distributed deletion lease.
3. Create a Redis deletion marker containing a unique operation ID.
4. Reject JWT authentication, refresh-family creation, export commits, and
   transaction/receipt/statement/Gmail writes for the marked user.
5. Capture the encrypted Gmail credential reference needed for best-effort
   external revocation.
6. In one reactive PostgreSQL transaction, explicitly delete
   `receipt_extractions`, `insights`, `anomaly_alerts`, and `transactions`, then
   delete `users`. V1–V11 cascades remove payment QR profiles, bills and their
   children, anomaly models, statement uploads/rows, Gmail connection and
   extraction rows, preferences, and anomaly transaction scores.
7. A database failure rolls the transaction back and removes the marker only
   when its operation ID still matches. The account remains usable.
8. After commit, retain the marker and atomically delete all indexed refresh
   families, their consumed-token sets, and the user-family index. Success is
   not returned before this completes. Clear refresh and CSRF cookies and
   release the deletion lease.

The account cannot be restored after the database commit. If post-commit Redis
session invalidation fails, the API returns a controlled failure and operators
must repair Redis invalidation; it does not pretend the account deletion was
fully completed. External Gmail revocation is best effort after local commit
and cannot restore locally erased credentials.

## Refresh-family index and access-token invalidation

User-index and deletion-marker Redis keys are HMAC-SHA-256 derived from the
canonical UUID with distinct domains. Index members are the existing
HMAC-derived family keys; the bounded ZSET default is ten active families.
One Lua creation operation checks the marker, removes only missing or
absolute-expired family members, enforces the configured maximum, creates the
family, indexes it, and expires both at the configured absolute timeout.
Logout, replay, expiration, user-unavailable revocation, and collision cleanup
remove indexed state without leaving a valid family unindexed.

Account-wide revocation is one bounded Lua operation. It verifies the marker's
operation ID, deletes every indexed family and known consumed set, then deletes
the index. A family created before the index existed is not discoverable by the
account-wide script. Current-format family state still names the marker and is
blocked by it. Truly legacy state can rotate only as far as the mandatory
PostgreSQL user lookup: the deleted user is unavailable, so no access token is
issued and the family plus consumed set are removed. Its absolute TTL remains
the crash-recovery bound.

Marker TTL is the greater of refresh absolute timeout and access-token lifetime
plus accepted skew. JWT authentication checks the marker after signature/claim
validation and before creating the authenticated principal; Redis errors fail
closed. Residual limitation: catastrophic Redis data loss that removes the
marker could allow an already-issued, otherwise-valid access token to work
until its short expiry, because normal JWT authentication does not query
PostgreSQL on every request.

## Gmail disconnection

`DELETE /gmail/disconnect` uses the existing Gmail route style and requires
bearer authentication, CSRF, exact Origin/Referer, and the fail-closed
`gmail-disconnect-user` policy. `deleteExtractions=false` retains imported
financial records. `deleteExtractions=true` deletes only
`email_extractions.user_id` rows whose Gmail origin is proven by the schema.
Transactions are retained because their origin is not constrained strongly
enough for safe deletion.

| Provider revoke | Local credential/extraction transaction | Result |
|---|---|---|
| Success | Success | Generic 200 disconnected |
| Timeout, transport, non-2xx, cancellation, or unusable encrypted credential | Success | Generic 200 disconnected; safe reason-code warning and low-cardinality metric |
| Success | Failure | Correlated 500 |
| Failure | Failure | Correlated 500 |
| Redis safety control unavailable | Not attempted | Correlated 503 |

The local transaction is authoritative: it sets disconnected state, nulls the
encrypted refresh token, timestamps the disconnect, and optionally deletes
attributable extraction rows. Provider response bodies and token-bearing URLs
are never logged.

## Provider privacy boundaries

Each optional provider path is checked against `user_consent_events` in the API
immediately before data leaves Duit; see `ConsentService.require`. The checks
cover direct API calls, retries and scheduled jobs.

Financial documents inherently contain personal text. Minimisation removes
Duit application identifiers, but it cannot remove personal information that
is part of the document itself. Before receipt text, statement text and email
subject/body reach the AI, `IdentifierRedaction` hides email addresses, MyKad,
card, Malaysian mobile and 10-digit-or-longer numbers. That does not apply to a
receipt photo, which Google Vision receives as it is. External provider retention and training terms
are controlled by those providers and deployment contracts, not by local
account deletion.

| Provider/path | Source and input | Transport / timeout | Local storage and logging |
|---|---|---|---|
| Gmail API | `GoogleGmailMessageProvider.messages`/`fetchMessage`; sender, subject, received time and bounded message body | HTTPS WebClient with OAuth bearer; no explicit per-sync timeout is currently configured | Body is transient; extraction fields are persisted. OAuth refresh token is AES-GCM encrypted. No body/token/provider error body is logged |
| Google Vision JVM SDK | `GoogleVisionSdkTextDetector.detectText`; receipt image bytes | Google SDK authenticated TLS; blocking SDK call runs on `boundedElastic`; no explicit per-call deadline is currently configured | No raw image file is created; only allowlisted extraction data is persisted. Error detail/path is sanitized |
| OCR sidecar | `SidecarOcrProvider.performOcr`; multipart receipt bytes | Private HTTP service; no explicit client timeout is currently configured | Bytes are processed in memory; sidecar logs size/options only, not contents, filenames, or exception bodies |
| Qwen | Receipt, statement and Gmail JSON providers; extracted OCR/statement/eReceipt text | HTTPS WebClient with provider API key; no explicit per-request timeout is currently configured | Parsed business fields persist; provider bodies/errors are not logged |
| Gemini | `GeminiAiExtractionProvider`; extracted receipt OCR text | HTTPS WebClient; receipt request timeout defaults to 30 seconds | Parsed receipt data persists; response/error bodies are not logged |
| Claude | Receipt, statement and Gmail JSON providers; extracted source text | HTTPS WebClient with `x-api-key`; no explicit per-request timeout is currently configured | Parsed business fields persist; provider bodies/errors are not logged |
| Azure Communication Services | `AzureEmailClient.send`; account email address and the confirmation, approval, password reset or password changed message. Approvers get the name and address of each person asking to join | HTTPS WebClient signed with the resource key; 20 seconds, never retried | Nothing is stored by Duit. Failures are logged without the address, the link or the provider response |

Apart from Azure Communication Services, which needs the address to deliver to,
provider requests do not add user UUIDs, Duit account email, JWTs, refresh
tokens, browser cookies, request correlation IDs, Redis identities, or unrelated
Authorization metadata. The only Authorization/API-key header is the provider
credential required for that provider. Tests inspect receipt, statement, and
Gmail payload builders for prohibited application identifiers.

## Uploads, temporary files, and minimisation

Receipt and statement multipart bodies retain their existing early rate limit,
size, type, and signature checks. DataBuffers are released after joining and on
cancellation. Receipt images and statement PDFs/text are held in request memory
and are not written to persistent raw-document storage. PDFBox and the Google
Vision SDK are blocking libraries and run on `boundedElastic`; reactive HTTP
providers remain non-blocking. Filenames are metadata only and never become
filesystem paths. Document contents are excluded from logs and controlled
errors. New receipt processing deliberately does not persist raw OCR text;
legacy V1–V11 values remain personal data and are included in export/deletion.

## Retention matrix

| Data | Effective retention |
|---|---|
| Account-owned PostgreSQL data | Until explicit item deletion where supported or account deletion |
| Gmail encrypted refresh token | Until disconnect, reconnection replacement, or account deletion |
| Gmail extraction records | Until optional destructive disconnect or account deletion |
| Transactions created from Gmail | Retained on disconnect; deleted only with account deletion or explicit transaction behavior |
| Bills and bill history | Retained after expiry; removed only by explicit supported bill deletion or account deletion |
| Receipt image / statement PDF | Request-memory lifetime only; no application raw-file persistence |
| Terms, Privacy Notice and permission history | For as long as the account exists, so Duit can show what was agreed and when (reg. 3, P.U.(A) 335/2013); removed by the account deletion cascade |
| Optional financial habits | Stored with the account until overwritten or deleted. Exported in `profile.json` and removed by the account deletion cascade. Encrypted backups follow the existing backup retention policy. |
| Export ZIP | Download lifetime; failed/cancelled/completed stream cleanup; matching stale files after 24 hours by default |
| Refresh family and consumed set | Configured absolute family timeout, 30 days by default |
| Duplicate refresh retry value | 30 seconds by default, encrypted |
| Password reset link (HMAC, user ID and password fingerprint) | 30 minutes |
| Email confirmation link (HMAC and user ID) | 24 hours |
| Request to join | A user row without `approved_at`, kept until it is answered. Declining deletes it with its confirmations |
| Daily request counts (`system_request_counts`) | 90 days. No user, IP address or real path |
| Error records (`system_errors`) | 30 days. No user, IP address, real path or error text |
| Gmail OAuth state | 10 minutes and one-time consumption |
| Deletion marker | Maximum of refresh absolute timeout and access-token lifetime plus skew |
| Expired guest bill access | Guest access is denied according to `bills.expires_at`; expiry does not physically delete the bill, items, participants or claims |
| Rate/quota/lease Redis data | Policy-derived bounded TTL; leases also expire after their configured duration |
| PostgreSQL backups | Operator-defined external retention; not synchronously changed by account deletion |

### Disaster-recovery deletion blocker

An older PostgreSQL backup can contain an account deleted after the snapshot.
The current Redis deletion marker is TTL-bound and shares the deployed VM
failure domain; it is not a durable deletion-reconciliation ledger. Item 8
therefore permits database recovery evidence to pass while leaving privacy
reconciliation `blocked` and production service exposure `false`.

No external deletion ledger is implemented. A correct future ledger requires
a different failure domain, HMAC-derived identifiers under a separately
recoverable key, authenticated/idempotent records, deletion waiting for ledger
durability, failure-closed behavior, restricted retention/access and a proven
reconciliation high-water mark. Until that separately reviewed architecture
exists, operators must not claim deletion-aware restoration or expose an old
restored production database. See
[`BACKUP_AND_DISASTER_RECOVERY.md`](BACKUP_AND_DISASTER_RECOVERY.md).

## Operational runbook

1. Keep `PRIVACY_EXPORT_ROOT` dedicated to Duit, non-symlinked, non-public, and
   writable only by the API identity. Monitor free disk and stale cleanup.
2. Keep rate limiting enabled in production. Alert on
   `ERR_RATE_LIMIT_SERVICE_503`, post-commit deletion failures,
   `duit_gmail_revocation_total`, and local disconnect failure metrics.
3. If deletion committed but session cleanup failed, preserve the deletion
   marker, verify its operation ID, revoke the user's indexed family keys, and
   do not recreate the PostgreSQL account as a repair action.
4. Redis loss invalidates normal refresh state. Treat deletion-marker loss as a
   higher-severity event until the maximum access-token lifetime has elapsed.
5. Apply a separately reviewed encrypted-backup retention and deletion policy.
   Do not tell users that online deletion immediately rewrites backups.
6. Review each enabled provider's contract, region, retention, access logs, and
   deletion process before production use. The application cannot verify
   provider-side erasure.

## Remaining limitations

- Backup and external-provider copies are not immediately erased by the online
  account-deletion request.
- Catastrophic Redis marker loss has the short-lived access-token residual risk
  described above.
- Gmail, Qwen, Claude, Google Vision, and the OCR sidecar paths listed without
  an explicit timeout rely on lower-level client/network defaults; this is an
  operational hardening gap, not a hidden guarantee.
- There is no user-facing device/family management history.
- There is no disaster-safe external deletion reconciliation source; an older
  restored production database remains blocked from user exposure.
- Guest participant data is controlled by the bill owner. Bill expiry restricts
  guest access without erasing owner history; a guest has no standalone Duit
  account deletion endpoint.
