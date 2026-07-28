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
| `POST /receipt/upload`, `POST /bills/from-receipt` | User | OCR + extraction AI | User | `receipt-processing` + quota + user/global lease |
| `POST /statements/upload` | User | PDF + categorisation | User | `statement-processing` + quota + user/global lease |
| `POST /insights/generate` | User | aggregation + AI | User | `insight-generation` + quota + user/global lease |
| `POST /gmail/sync` | User | provider + parsing | User | `gmail-sync` + quota + user/global lease |
| `GET /merchants/categorise` | User | embedding fallback | User | `merchant-semantic` + quota + user/global lease |
| `GET /guest/bills/**` | Public | token probing | Share token + IP | `guest-read` |
| non-GET `/guest/bills/**` | Public | unauthenticated mutation | Share token + IP | `guest-write` |
| other authenticated routes | User | broad protection | User | `authenticated-fallback` |

`OPTIONS`, health, ping, and documentation assets are exempt. Specialized
routes are excluded from the broad fallback. Exact personal/system merchant
matches bypass the semantic policy because no embedding call occurs. A
persisted statement result is returned before the expensive policy is
subscribed, so an idempotent replay does not consume quota.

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
| Receipt | 6 / hour | 30 | 1 / 2 |
| Statement | 4 / hour | 10 | 1 / 1 |
| Insight | 4 / hour | 8 | 1 / 2 |
| Gmail sync | 1 / 5 min | 24 | 1 / 2 |
| Merchant semantic | 20 / hour | 100 | 1 / 2 |
| Guest read | 60 / min | — | — |
| Guest write | 15 / 5 min | — | — |
| Authenticated fallback | 120 / min | — | — |

All values are configuration-backed and require tuning from production metrics.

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
- `duit_concurrency_active`
- `duit_rate_limit_redis_latency`

Labels contain policy/outcome only, never identity or request ID. Denial logs
contain request ID, normalized path, policy, decision, and retry seconds, but
not the Redis key.

Run `./gradlew test --tests 'com.duit.ratelimit.*'` and
`./gradlew redisIntegrationTest`. The latter uses `redis:7.2-alpine` and fails
rather than silently skipping when Docker is unavailable. Thresholds require
ongoing operational tuning. Gateway volumetric protection, MFA, and refresh
token rotation remain future work.
