# Authentication and Request Correlation

## Scope

This document describes Duit's access-token lifetime, request correlation,
security error envelopes, server logging, and browser session-expiry behavior.
It does not introduce refresh tokens or change database migrations.

## JWT configuration

JWT settings are bound once through the validated `JwtProperties` configuration:

| Property | Environment variable | Validation |
| --- | --- | --- |
| `jwt.secret` | `JWT_SECRET` | at least 32 UTF-8 bytes |
| `jwt.expiry-seconds` | `JWT_EXPIRY` | positive |
| `jwt.allowed-clock-skew-seconds` | `JWT_ALLOWED_CLOCK_SKEW_SECONDS` | 0 through 300 |

There is no production fallback secret. Missing or invalid settings stop
application startup. Secrets are never written to logs. Issuer and audience
claims are not introduced in this phase to avoid changing the established
client contract; this is a deliberate limitation.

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
- a valid HMAC-SHA-256 signature.

Validation uses only the configured clock skew. One validated token object is
created per authenticated request and carried in Spring Security's
authentication details. The user ID, JTI, and expiry are not parsed separately.
JWT parsing errors produce the same public 401 response and never expose whether
the signature, expiry, or claim validation failed.

## Logout and blocklisting

Logout uses the already validated token. Its Redis blocklist TTL is calculated
from the injected clock to the token's validated expiry. A token with no
positive remaining lifetime is not written to Redis. Redis access remains
reactive; no blocking call is added to the WebFlux request path.

## Request ID lifecycle

`RequestCorrelationWebFilter` runs before Spring Security and owns
`X-Request-ID`.

1. An incoming ID is accepted only if it is a canonical UUID.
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

## Frontend session expiry

The frontend persists the token, user, and server-issued `expiresAt` together.
It validates the expiry as an absolute instant and applies a five-second
client-side safety skew. Invalid or expired persisted sessions are discarded.

For an active session, the frontend:

- schedules automatic clearing at the safety-adjusted expiry;
- replaces the existing timer when a new session is installed;
- chunks timers that exceed the browser's maximum safe timeout;
- re-checks expiry when the tab becomes visible;
- re-checks expiry in route guards;
- clears token, user, expiry, and cached transaction state together;
- clears the session on a 401 without redirect loops on public or guest routes.

The login screen can display the controlled message, “Your session has expired.
Please sign in again.” Unexpected failures may also show a compact support
reference. The response-body request ID is preferred, with `X-Request-ID` as a
fallback.

## Known limitation and future design

Access tokens remain in `localStorage`. This is vulnerable if an attacker gains
same-origin script execution through XSS. A later security phase should add
short-lived access tokens plus rotating, revocable refresh tokens stored in
`Secure`, `HttpOnly`, `SameSite` cookies. Refresh-token rotation, reuse
detection, device/session management, and issuer/audience rollout should be
designed together.

## Troubleshooting

Ask the user for the compact reference ID shown by the frontend, or read
`X-Request-ID` from the failing HTTP response. Search server completion and
error logs for that UUID. Do not request the user's JWT, financial payload, or
provider credentials.
