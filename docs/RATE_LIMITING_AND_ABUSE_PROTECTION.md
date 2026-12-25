# Rate limiting and abuse protection

## Purpose and threat model

Duit uses Redis-backed operational controls to reduce credential stuffing,
guest-token probing, retry storms, and concurrent OCR/AI work on the 2-vCPU
production VM. These controls reduce abuse; they do not make credential attacks
impossible. IP controls can also affect unrelated users behind a shared NAT.

Redis 7.2 is the production authority through Spring's reactive Redis API.
There is no JVM-local production fallback, so decisions are shared by future
API instances.

## Route and policy inventory

| Method and route | Auth | Cost / risk | Private identity | Policy |
|---|---|---|---|---|
| `POST /auth/login` | Public | BCrypt / credential stuffing | IP; normalized email + IP | `auth-login-ip`, `auth-login-identity` |
| `POST /auth/register` | Public | BCrypt + write | IP; normalized email + IP | `auth-register-ip`, `auth-register-identity` |
| `POST /auth/password-reset/request` | Public | outgoing email / inbox flooding | IP; normalized email from any IP | `auth-password-reset-ip`, `auth-password-reset-email` |
| `POST /auth/password-reset/confirm` | Public | BCrypt / link guessing | IP | `auth-password-reset-ip` |
| `POST /auth/email-confirmation/request` | Public | outgoing email / inbox flooding | IP; normalized email from any IP, counted apart from password resets | `auth-password-reset-ip`, `auth-password-reset-email` |
| `POST /auth/email-confirmation/confirm` | Public | link guessing | IP | `auth-password-reset-ip` |
| `POST /auth/refresh` | Cookie + CSRF | rotation / replay probing | IP; refresh-session token | `auth-refresh-ip`, `auth-refresh-session` |
| `POST /auth/logout` | Cookie + CSRF | family revocation | IP | `auth-logout-ip` |
| `POST /receipt/upload`, `POST /bills/from-receipt` | User | Multipart body + OCR + extraction AI | User | early `receipt-processing` bucket, then quota + user/global lease |
| `POST /statements/upload` | User | Multipart body + PDF + categorisation | User | early `statement-processing` bucket, then quota + user/global lease |
| `POST /drive/receipts/{id}` | User | Multipart body + Google Drive upload | User | `drive-receipt` + user/global lease |
| `POST /insights/generate` | User | aggregation + AI | User | `insight-generation` + quota + user/global lease |
| `POST /gmail/sync` | User | provider + parsing | User | `gmail-sync` + quota + user/global lease |
| `POST /privacy/export` | User + password + CSRF | BCrypt, database scan, ZIP and disk | User | `privacy-export-user` + daily quota + user/global lease |
| `POST /privacy/delete-account` | User + password + CSRF | destructive graph and session revocation | User + IP | `privacy-delete-user-ip` + user lease |
| `DELETE /gmail/disconnect` | User + CSRF | credential erasure and optional extraction deletion | User | `gmail-disconnect-user` |
| `GET /merchants/categorise` | User | embedding fallback | User | `merchant-semantic` + quota + user/global lease when semantic work is needed |
| manual transaction merchant resolution | User | possible embedding fallback | User | `merchant-semantic` + quota + user/global lease when semantic work is needed |
| `GET /guest/bills/**` | Public | token probing | IP and share token + IP | `guest-read-ip` and `guest-read-token-ip` |
| non-GET `/guest/bills/**` | Public | unauthenticated mutation | IP and share token + IP | `guest-write-ip` and `guest-write-token-ip` |
| other authenticated routes | User | broad protection | User | `authenticated-fallback` |

`OPTIONS`, health, ping, and documentation assets are exempt. Specialized
routes are excluded from the broad fallback. Exact personal/system merchant
matches bypass the semantic policy because no embedding call occurs. A
persisted statement result is returned before the expensive policy is
subscribed, so an idempotent replay does not consume quota.

Guest requests consume both applicable buckets in a deterministic sequence,
even when the first decision denies the request. This makes token rotation
unable to evade the independent IP bucket. If either bucket denies, Duit
returns one generic response whose `Retry-After` is the longest wait among the
denied policies—the first instant at which all policies can allow the request.
Because every evaluated bucket consumes independently, a denied token/IP check
may still consume IP allowance (and conversely); this intentionally resists
probing across many guessed tokens. Policy names and combined remaining counts
are not exposed to the client.

## Multipart protection boundary

The security-chain rate-limit filter runs after authentication and performs the
token-bucket decision for receipt, statement, and bill-receipt uploads before
Spring subscribes to the multipart body. On denial, file content is not joined,
hashed, parsed, or passed to a service/provider.

For allowed uploads the filter records a typed, request-local consumed permit.
The operation layer must present that exact user/policy permit, then performs
cheap file validation, quota preview, user/global lease acquisition, quota
consumption, and provider work. The coordinator's `protectAfterRateCheck`
variant deliberately skips only the already-consumed token bucket; it does not
skip quotas or leases. This separation prevents double charging while retaining
all expensive-operation controls. A persisted statement idempotency result can
still return after parsing/hash identification without consuming provider quota
or acquiring a provider lease.

## Embedding-provider protection map

Embedding work must be requested with an explicit semantic call mode:

- interactive preview and manual transaction creation use `merchant-semantic`;
- an exact user preference or exact system baseline returns before acquiring
  the semantic policy;
- receipt, statement, and Gmail categorisation use an explicit
  `ENCLOSED_BY_EXPENSIVE_OPERATION` mode because their enclosing OCR/import/sync
  policy already protects provider cost and concurrency;
- automatic imported-transaction persistence uses `NO_PROVIDER_CALL`, so one
  import cannot consume a separate interactive merchant quota for every row.

There is no default “unprotected semantic fallback” mode. Merchant creation
and its best-effort embedding enrichment execute within the selected
interactive or enclosing protection boundary.

## Atomic Redis controls

The token bucket Lua script reads Redis server time, refills, decides, consumes
one token, persists state, and applies a bounded TTL atomically. Capacity allows
a controlled burst. Redis returns remaining allowance, retry duration, and
reset information.

Daily quota uses a separate Lua counter with an atomically created TTL and
resets at 00:00 UTC. Quota is previewed before lease acquisition and consumed
after all leases are acquired, immediately before provider work. Malformed or
concurrency-rejected requests do not consume quota. Provider failures after
work starts do consume quota. These are operational controls, not billing
records.

Distributed concurrency uses a Redis sorted set. One Lua script removes expired
owners, checks the limit, and adds a random opaque owner with an expiry score.
Release removes only the matching owner token. `Mono.usingWhen` releases on
success, error, or cancellation. TTL expiry recovers capacity after crashes.
Lease duration is bounded from one second to 30 minutes.

Privacy export transfers its acquired user/global lease handle into the HTTP
response-body publisher. The leases therefore remain held during password
verification, archive creation, response streaming and awaited temporary-file
cleanup, and release only when the body completes, fails or is cancelled.

## Privacy-safe identities and proxy trust

Keys use HMAC-SHA-256 over `policy : identity type : canonical identity` with
the dedicated `RATE_LIMIT_KEY_SECRET`. Raw emails, UUIDs, IPs, guest tokens,
participant tokens, and merchant names do not appear in Redis keys, logs, or
metrics. The secret must be at least 32 UTF-8 bytes and must not be
`JWT_SECRET`. Rotation intentionally resets effective limiter identities.

The socket peer is authoritative unless it is within
`RATE_LIMIT_TRUSTED_PROXIES`. Only then are `Forwarded`, `X-Forwarded-For`, or
`X-Real-IP` evaluated from the API backwards to the first untrusted address.
Malformed, oversized, hostname, and obfuscated values fall back to the
immediate peer. IPv4, IPv6, and IPv4-mapped IPv6 are normalized.

Production Compose fixes `duit-private` to `172.30.0.0/24` and trusts that
private subnet plus loopback. Spring's implicit forwarded-header rewriting is
disabled. Caddy and proxy trust must be configured correctly; never trust an
Internet CIDR.

## Default policies

| Policy | Bucket | UTC daily quota | User/global concurrency |
|---|---:|---:|---:|
| Login IP | 10 / 15 min | — | — |
| Login email + IP | 5 / 15 min | — | — |
| Registration IP | 5 / hour | — | — |
| Registration email + IP | 3 / hour | — | — |
| Refresh IP | 60 / 15 min | — | — |
| Refresh session | 30 / 15 min | — | — |
| Logout IP | 30 / 15 min | — | — |
| Receipt | 6 / hour | 30 | 1 / 2 |
| Statement | 4 / hour | 10 | 1 / 1 |
| Insight | 4 / hour | 8 | 1 / 2 |
| Gmail sync | 1 / 5 min | 24 | 1 / 2 |
| Privacy export | 2 / hour | 5 | 1 / 1 |
| Account deletion user + IP | 2 / hour | — | 1 / — |
| Gmail disconnect | 3 / hour | — | — |
| Merchant semantic | 20 / hour | 100 | 1 / 2 |
| Guest read IP | 2400 / min | — | — |
| Guest read token + IP | 1200 / min | — | — |
| Guest write IP | 1200 / 5 min | — | — |
| Guest write token + IP | 600 / 5 min | — | — |
| Authenticated fallback | 300 / min | — | — |

The guest limits are sized for a table of friends on one Wi-Fi address: every tap
on a split is one small write, and every open page then reads the split again, at
most once a second. Guessing a link stays hopeless at that rate, because share
tokens are long random values, and a split stops at 100 people.

All values are configuration-backed and require tuning from production metrics.
When rate limiting is enabled, startup validates that every built-in policy is
present. Each policy's `identity-strategy` is also enforced before key
derivation; a code/configuration mismatch fails as an internal configuration
error rather than masquerading as HTTP 429. Unknown extra policy definitions
remain available for future extensions.

## Failure and HTTP contract

Security-sensitive writes and expensive operations fail closed on Redis timeout
or outage. Guest reads and the broad low-cost authenticated fallback default to
fail-open. An outage is never reported as quota exhaustion.

- `429 ERR_RATE_LIMIT_429`: too many requests.
- `429 ERR_QUOTA_EXCEEDED_429`: daily operational quota exhausted.
- `429 ERR_CONCURRENCY_LIMIT_429`: operation already in progress.
- `503 ERR_RATE_LIMIT_SERVICE_503`: limiter infrastructure unavailable.

Responses use Duit's correlated error envelope. `Retry-After` rounds upward to
whole seconds. Accurate responses may include `RateLimit-Limit`,
`RateLimit-Remaining`, and `RateLimit-Reset`; CORS exposes all four headers.
No internal policy key or identity is public.

## Frontend and observability

The frontend parses delta-seconds and HTTP-date `Retry-After`, shows one
accessible authentication countdown, and disposes its timer on unmount. A 429
does not clear the session. Expensive and guest mutations are never
automatically retried, preserving reviewed receipt and selected guest state.
The safe 503 message and support request ID remain available.

Micrometer publishes low-cardinality:

- `duit_rate_limit_decisions_total`
- `duit_rate_limit_retry_after_seconds`
- `duit_quota_decisions_total`
- `duit_concurrency_lease_decisions_total`
- `duit_concurrency_active_local`
- `duit_rate_limit_redis_latency`

Labels contain policy/outcome only, never identity or request ID. Denial logs
contain request ID, normalized path, policy, decision, and retry seconds, but
not the Redis key.

`duit_concurrency_active_local` is the number of protected operations currently
executing in this application process after leases were acquired. It is not a
global Redis lease count. It is decremented exactly once on success, error, or
cancellation even if a Redis lease has already expired or release fails.
Distributed concurrency authority remains the Redis sorted-set leases and the
lease-decision counters.

Run `./gradlew test --tests 'com.duit.ratelimit.*'` and
`./gradlew redisIntegrationTest`. The latter uses `redis:7.2-alpine` and fails
rather than silently skipping when Docker is unavailable. Refresh-session
subjects are HMAC-derived by the same privacy-safe identity mechanism; raw
cookies never become Redis keys. Refresh and logout fail closed and are limited
before refresh-family lookup. Thresholds require ongoing operational tuning.
These application controls are not volumetric DDoS
protection: connection exhaustion and traffic saturation must be handled by
Caddy, host/network controls, and a future managed edge. MFA remains future
work; refresh-token rotation is described in `docs/SESSION_SECURITY.md`.
