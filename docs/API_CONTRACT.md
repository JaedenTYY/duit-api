# Duit API Contract

This document defines the current public HTTP contract for Duit. It is intentionally pragmatic: it standardises the rules clients depend on without renaming existing paths or redesigning resource flows.

## Compatibility and versioning

Duit currently has no committed external public API version. Backend and frontend contract changes may be coordinated together while `duit-web` is the only supported client. Do not introduce `/v1` or media-type versioning until external consumers require a stable multi-version contract.

Breaking public changes later should use an explicit new API version. Non-breaking changes include adding optional response fields, documenting additional errors, and tightening documentation to match runtime behavior.

## Paths and methods

Existing paths are stable for compatibility. Do not rename `/receipt`, `/api/ping`, action endpoints, or guest paths for style alone.

General success semantics:

- resource creation that already returns `201 Created` keeps returning `201`;
- state-changing command endpoints that return current state use `200 OK`;
- bodyless deletes use `204 No Content`;
- binary export and OAuth redirects are not wrapped in the JSON success envelope.

## JSON envelopes

Normal JSON success responses use:

```json
{
  "data": {},
  "meta": {
    "timestamp": "2026-07-01T00:00:00Z",
    "requestId": "00000000-0000-4000-8000-000000000000"
  }
}
```

Normal JSON errors use:

```json
{
  "error": {
    "code": "ERR_VALIDATION_001",
    "message": "Request validation failed",
    "requestId": "00000000-0000-4000-8000-000000000000",
    "fields": {
      "fieldName": "Field-specific message"
    }
  }
}
```

Clients must branch on `error.code`, not prose `error.message`.

Legitimate non-envelope responses:

- `204 No Content` deletes;
- `POST /privacy/export` returns `application/zip`;
- `GET /gmail/callback` returns `302 Found`;
- dev/demo-only endpoints may keep development-specific response shapes.

## Legal confirmations and permissions

- `GET /legal/documents/{terms|privacy}?language=en|ms` is public;
- `POST /auth/register` requires `acceptedTermsVersion` and `acknowledgedPrivacyVersion`, both the current versions. A stale or unknown version returns `409 ERR_LEGAL_VERSION_409` and creates nothing;
- `GET /legal/status` and `POST /legal/acceptances` serve accounts made before the current versions;
- `GET /privacy/consents` and `PUT /privacy/consents/{purpose}` read and change `receipt_scan`, `statement_import`, `gmail_import`, `weekly_insight` and `drive_storage`. Withdrawing `gmail_import` or `drive_storage` also disconnects that service;
- `GET /privacy/activity` lists the caller's own confirmations and permission changes;
- an optional provider action without permission returns `403 ERR_CONSENT_REQUIRED_403`. Giving permission before confirming the current documents returns `403 ERR_LEGAL_REQUIRED_403`.

## Identifier errors and non-disclosure

- malformed UUID syntax returns `400 ERR_BAD_REQUEST_001`;
- well-formed absent resources return the safe domain `404`;
- well-formed cross-user resources return the same safe `404` behavior and must not reveal another user's data.

## Money and decimals

Authoritative monetary write fields are JSON strings, never JSON numbers. The server uses strict decimal-string deserialization and `FinancialDecimalPolicy`.

Examples:

- accepted where domain-valid: `"12.34"`;
- rejected: `12.34`;
- rejected where exponent syntax is prohibited: `"1e3"`.

Read models also expose financial amounts as strings unless the field is clearly non-money analytics.

## Date and reporting time

`Instant` fields are serialized as `type: string`, `format: date-time` UTC instants.

Monthly financial reporting interprets `year` and `month` in `Asia/Kuala_Lumpur` using `[startInclusive, endExclusive)` periods.

## PATCH null semantics

The current PATCH contracts use omitted or `null` values as "no change" where the service already behaves that way. Examples:

- `UpdateTransactionRequest.categoryId`;
- `UpdateTransactionRequest.description`;
- `UpdatePaymentQrProfileRequest.qrImageUrl`;
- `UpdatePaymentQrProfileRequest.qrPayload`.

`null` does not mean "clear" for those fields. A future clear operation needs an explicit contract change.

## Transaction pagination

`GET /transactions` uses cursor/keyset pagination ordered by:

1. `occurredAt DESC`
2. `id DESC`

Contract:

- `limit` default: `20`;
- `limit` minimum: `1`;
- `limit` maximum: `100`;
- `cursor` and `cursorId` must be both absent or both present.

New genuinely unbounded history endpoints should use cursor/keyset pagination with the same default and maximum unless a specific domain reason requires a different shape.

## Idempotency and retry

`POST /transactions` requires `Idempotency-Key`:

- `1..128` characters;
- pattern `[A-Za-z0-9._:-]+`;
- 24-hour durable server idempotency record;
- same key + same request replays the stored successful transaction-create result;
- same key + different request returns `ERR_IDEMPOTENCY_CONFLICT_409`;
- in-progress same-key contention returns `ERR_IDEMPOTENCY_IN_PROGRESS_409` with bounded `Retry-After`.

`POST /guest/bills/{shareToken}/join` also requires `Idempotency-Key` with the same syntax, but its lifetime is different:

- the operation identity is scoped to the bill/participant lifetime;
- same bill + same key + same canonical display name returns the same participant and participant token;
- same key + different canonical display name returns `ERR_BILL_JOIN_IDEMPOTENCY_CONFLICT_409`.

Do not document guest join as a 24-hour idempotency record.

## Optimistic concurrency

Transactions expose `version`. PATCH requires `expectedVersion` in the body. DELETE requires `expectedVersion` in the query. Stale writes return `ERR_TX_STALE_409`.

Split bills expose `allocationVersion` so a page can ignore an answer older than the one it shows. Requests do not send it back: each names one person's part of one item, or the exact thing to change, and the bill's row lock puts them in order. Marking someone as paid sends the `amount` the owner saw; if it has changed, `ERR_BILL_STALE_409`.

Clients must refetch and ask the user to review stale state; they must not auto-merge financial mutations.

`GET /bills/{id}/events` and `GET /guest/bills/{shareToken}/events` are Server-Sent Events. They carry no data beyond "something changed"; the client then asks for the current state.

## Guest capability headers

`X-Participant-Token` is an opaque guest bearer capability token. It is required for guest summary lookup, must be treated as sensitive, and must not be logged or used as a metric label.

`X-Member-Token` is the group equivalent: an optional opaque capability token on `GET /guest/split-groups/{shareToken}` that identifies the guest's group membership. The same handling rules apply.

Current server-generated participant tokens fit well under the public transport bound. The API documents the token as opaque and bounded, not as a public encoding algorithm.

## Multipart uploads

Receipt image upload endpoints:

- `POST /receipt/upload`;
- `POST /bills/from-receipt`;
- content type: `multipart/form-data`;
- field name: `file`;
- supported file MIME types: `image/jpeg`, `image/png`, `image/webp`;
- server default maximum: 10 MB.

Statement upload:

- `POST /statements/upload`;
- content type: `multipart/form-data`;
- field name: `file`;
- supported file MIME type: `application/pdf`;
- server maximum: 10 MB.

Do not advertise HEIC/HEIF until the complete runtime validation path supports those formats.

## Auth, CSRF, CORS, and rate limits

JWT-protected operations are documented with bearer auth. Public operations clear bearer auth in OpenAPI.

Cookie/refresh-sensitive operations require the existing CSRF/origin controls. CSRF is not an authorization scheme.

Rate-limited operations return `429` with stable error codes and bounded headers:

- `Retry-After`;
- `RateLimit-Limit`;
- `RateLimit-Remaining`;
- `RateLimit-Reset`.

Do not expose Redis keys, user IDs, idempotency keys, request hashes, share tokens, or participant tokens in logs or metric labels.

## Provider failures

Current policy:

- invalid user/file/domain content returns `422` where existing domain semantics use it;
- provider or infrastructure temporary unavailability returns `503`;
- unknown server bugs return a controlled `500`.

Do not expose provider payloads, secrets, raw stack traces, or provider-specific internals.

## Generated client ownership

The backend springdoc output is the source of truth for `openapi.json`.

Frontend generated files under `src/api/generated/**` are generated by Orval and must not be hand-edited. Handwritten wrappers may remain where they manage app behavior such as auth refresh, upload handling, idempotency-key lifecycle, or local state, but they should import generated request/response types instead of duplicating API shapes.

The frontend stores OpenAPI provenance separately from `openapi.json` so the spec remains deterministic.
