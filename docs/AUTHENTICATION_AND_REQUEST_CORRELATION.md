# Authentication and Request Correlation

## Scope

This document describes Duit's access-token lifetime, request correlation,
security error envelopes, and server logging. Rotating browser sessions and
CSRF are specified in [SESSION_SECURITY.md](SESSION_SECURITY.md). They use
Redis and do not change database migrations.

## JWT configuration

JWT settings are bound once through the validated `JwtProperties` configuration:

| Property | Environment variable | Validation |
| --- | --- | --- |
| `jwt.secret` | `JWT_SECRET` | at least 32 UTF-8 bytes |
| `jwt.expiry-seconds` | `JWT_EXPIRY` | positive |
| `jwt.issuer` | `JWT_ISSUER` | nonblank exact issuer |
| `jwt.audience` | `JWT_AUDIENCE` | nonblank exact audience |
| `jwt.allowed-clock-skew-seconds` | `JWT_ALLOWED_CLOCK_SKEW_SECONDS` | 0 through 300 |

There is no production fallback secret. Missing or invalid settings stop
application startup. Secrets are never written to logs. The parser requires
the configured issuer, audience, and `token_type=access`.

## Issuance and expiry source of truth

`JwtService` receives a `java.time.Clock`. Token issuance reads that clock once,
truncates the instant to JWT's second precision, and derives one expiry:

```text
issuedAt = clock.instant() truncated to seconds
expiresAt = issuedAt + configured expirySeconds
```

The same `expiresAt` is signed into the JWT and returned in `AuthResponse`.
Registration and login use the same issuance method, so the response cannot
drift from the token. The response value—not a frontend duration and not a
client-decoded token—is authoritative for browser session expiry.

Each access token requires:

- a UUID subject containing the user ID;
- a nonblank JWT ID (`jti`);
- issued-at (`iat`);
- expiration (`exp`);
- the configured issuer and audience;
- `token_type=access`;
- a valid HMAC-SHA-256 signature.

Validation uses only the configured clock skew. One validated token object is
created per authenticated request and carried in Spring Security's
authentication details. The user ID, JTI, and expiry are not parsed separately.
JWT parsing errors produce the same public 401 response and never expose whether
the signature, expiry, or claim validation failed.

`expiresAt` is the nominal signed expiration and is the only expiry returned to
the frontend. The parser's final acceptance horizon is:

```text
acceptedUntil = expiresAt + allowedClockSkewSeconds
```

The skew is a validation tolerance for small server clock differences. It does
not extend the browser session and is never added to `AuthResponse.expiresAt`.

## Logout and blocklisting

Logout uses the already validated token. Its Redis blocklist TTL is calculated
from the injected clock to `acceptedUntil`, rather than merely to the nominal
expiration. Any positive fractional second is rounded upward so Redis keeps the
JTI blocked through every instant at which validation can still succeed. Once
the complete acceptance horizon has passed, no Redis entry is created. Redis
access remains reactive; no blocking call is added to the WebFlux request path.

## Email identity and duplicate registration

All authentication email lookups use one normalization function:

```text
normalizedEmail = input.trim().lowercase(Locale.ROOT)
```

Registration uses the same normalized value for its friendly existence check
and database insert; login uses it for lookup. Raw email input is not persisted.
The database unique constraint remains authoritative under concurrent
registration. Only PostgreSQL SQLSTATE `23505` for the users-email unique
constraint becomes the controlled `ERR_AUTH_002` conflict. Other database
failures remain internal errors and do not expose SQL, constraint names, or
driver messages.

## Request ID lifecycle

`RequestCorrelationWebFilter` runs before Spring Security and owns
`X-Request-ID`.

1. An incoming ID is accepted only if it is canonical 36-character UUID text.
2. Missing, overlong, or malformed input is replaced with a generated UUID.
3. The authoritative ID and request start time are stored in
   `ServerWebExchange` attributes and Reactor Context.
4. The same ID is written to `X-Request-ID` on the response.
5. Controllers and error writers read the exchange context when constructing
   response envelopes.
6. A completion log uses the same context.

MDC is used only while emitting a completion record. It is not the source of
truth, which avoids ThreadLocal cross-request leakage in reactive execution.
`X-Request-ID` is accepted and exposed by CORS, including normal preflight
handling.

Input is case-insensitive and output is normalized to lowercase. The nil UUID
and non-RFC variants are rejected. The accepted variant is the standard RFC
4122/RFC 9562 variant, while UUID versions are deliberately not restricted to
versions 1–5, so canonical UUIDv7 correlation IDs are valid. Missing,
malformed, non-canonical, or oversized values are replaced by a generated
UUIDv4.

Successful envelopes retain:

```json
{
  "data": {},
  "meta": {
    "timestamp": "2026-07-27T00:00:00Z",
    "requestId": "72d828b5-17bb-40d3-a22d-dbd5af75fd0b"
  }
}
```

Error envelopes retain:

```json
{
  "error": {
    "code": "ERR_INTERNAL_500",
    "message": "An unexpected error occurred",
    "requestId": "72d828b5-17bb-40d3-a22d-dbd5af75fd0b"
  }
}
```

## Security failures

Spring Security writes the standard JSON error envelope:

- 401 uses `ERR_AUTH_001` and `Authentication required`;
- 403 uses `ERR_AUTH_003` and `Access denied`.

Missing, malformed, expired, invalid-signature, invalid-claim, and blocklisted
tokens are intentionally indistinguishable to clients. Public and CORS
preflight routes remain available.

## Safe public errors

Exception messages are internal diagnostics, not an API contract.
`GlobalExceptionHandler` maps every supported exception type to an explicit,
controlled public message. Controlled Bean Validation field messages may be
returned. Arbitrary provider, database, SQL, filesystem, JWT, or application
exception messages are never copied into response bodies. Unexpected failures
return exactly:

```text
An unexpected error occurred
```

Unexpected errors are logged server-side with their request ID and stack trace.
Clients can give the reference ID to support without exposing internal details.

Built-in WebFlux errors use the same `ApiError` envelope. Required framework
headers, such as `Allow` and `Accept`, are preserved.

| Exception or condition | Status | Public code | Public message |
| --- | ---: | --- | --- |
| Malformed body, invalid path/query conversion (`ServerWebInputException`) | 400 | `ERR_BAD_REQUEST_001` | Request body or parameter is invalid |
| Missing required request value (`MissingRequestValueException`) | 400 | `ERR_BAD_REQUEST_001` | Required request value is missing |
| Bean or handler-method validation | 400 | `ERR_VALIDATION_001` | Request validation failed |
| Missing route/resource (`NoResourceFoundException`) | 404 | `ERR_NOT_FOUND_404` | Resource not found |
| Unsupported HTTP method (`MethodNotAllowedException`) | 405 | `ERR_METHOD_NOT_ALLOWED_405` | HTTP method is not allowed |
| No acceptable response representation (`NotAcceptableStatusException`) | 406 | `ERR_NOT_ACCEPTABLE_406` | Requested response format is not available |
| Request exceeds the configured codec limit (`DataBufferLimitException`) | 413 | `ERR_PAYLOAD_TOO_LARGE_413` | Request payload is too large |
| Unsupported request content type (`UnsupportedMediaTypeStatusException`) | 415 | `ERR_UNSUPPORTED_MEDIA_415` | Request media type is not supported |
| Unexpected application failure | 500 | `ERR_INTERNAL_500` | An unexpected error occurred |

If an error happens after the HTTP response is already committed, WebFlux
cannot replace the partially written body with a new JSON envelope. The
correlation filter still installs `X-Request-ID` before downstream handling,
and the completion/error log retains the request ID. This is a transport
limitation rather than a second public error format.

## Request-completion logging

One completion record is emitted per handled request and contains:

- request ID;
- HTTP method;
- matched route pattern, or `<unmatched>` when routing did not complete;
- response status;
- duration in milliseconds.

The logger does not record authorization headers, JWTs, request or response
bodies, raw query values, financial payloads, OCR/Gmail content, guest tokens,
embeddings, or provider keys. Controlled 4xx responses are warning records;
unexpected 5xx responses include the exception and request ID.

## Frontend access-token expiry

The frontend keeps the token, user, and server-issued `expiresAt` together in
memory only. It validates the expiry as an absolute instant and applies a
five-second client-side safety skew. Invalid or expired sessions trigger one
coordinated cookie-based refresh instead of restoring persistent bearer data.

For an active session, the frontend:

- schedules automatic refresh at the safety-adjusted expiry;
- replaces the existing timer when a new session is installed;
- chunks timers that exceed the browser's maximum safe timeout;
- re-checks expiry when the tab becomes visible;
- re-checks expiry in route guards;
- clears token, user, expiry, and cached transaction state together;
- refreshes one controlled authentication 401 when the request can be replayed
  safely;
- clears the session when refresh fails, without public/guest redirect loops.

The login screen can display the controlled message, “Your session has expired.
Please sign in again.” Unexpected failures may also show a compact support
reference. The response-body request ID is preferred, with `X-Request-ID` as a
fallback.

Refresh tokens are opaque, rotated, replay-detecting, and held only in an
HttpOnly cookie. Access tokens are never restored from browser storage. See
`docs/SESSION_SECURITY.md` for CSRF, cross-tab coordination, Redis-loss, and
browser-cookie limitations.

## Troubleshooting

Ask the user for the compact reference ID shown by the frontend, or read
`X-Request-ID` from the failing HTTP response. Search server completion and
error logs for that UUID. Do not request the user's JWT, financial payload, or
provider credentials.
