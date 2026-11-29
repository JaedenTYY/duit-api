# Phase 2 Item 8 — Provider and integration correctness

Verified baselines: backend `7c97d5522e06344da21f1a885e35fe73aecc92fd`;
frontend `ceec5b53e0a73b155e6dabfcbe345c20a63c799c`.
Implementation is local and uncommitted. No migration, provider inference call,
deployment, or dependency addition is part of this work. The final amendment adds
one provider-neutral error code and updates the generated frontend contract accordingly.

## Provider architecture

Google Vision detects receipt text; Gemini proposes structured receipt data;
Duit validates it; the user reviews it; the existing confirmation workflow alone
creates a transaction. Receipt total remains authoritative. Item/subtotal
discrepancies remain review signals rather than a new reconciliation requirement.

Production explicitly selects `OCR_PROVIDER=google-vision`, `AI_PROVIDER=gemini`,
`INSIGHT_AI_PROVIDER=gemini`, `APP_MOCK_AI=false`, `STATEMENT_PROVIDER=gemini`,
`STATEMENT_AI_PROVIDER=gemini`, `GMAIL_PROVIDER=google`, and
`GMAIL_AI_PROVIDER=gemini`. Statement and email extraction also support Claude
and Qwen. The legacy `STATEMENT_PROVIDER=ai` alias uses `STATEMENT_AI_PROVIDER`.
Gemini statement extraction requests up to 32,768 output tokens, with the shared
500-row validation limit. Gmail extraction uses `GEMINI_MAX_OUTPUT_TOKENS`.
Both adapters require a completed candidate and reject refusals and output
truncation before parsing. Confirm that the selected Gemini model supports the
statement output budget before staging.
The sidecar remains optional and production Vision needs no Python service.

Normal `prod`/`production` profiles reject all mock providers, including when
combined with `demo`. Dev/test/demo profiles retain explicitly selected mocks.
APP_MOCK_AI overrides receipt and insight AI only. The test profile selects
mock OCR/AI/embeddings so context startup never initializes a real Vision client.

## Architectural decision: one 384-dimensional model and compatible corpus

The invariant is one explicitly configured embedding model, exactly 384 dimensions,
and one merchant corpus generated in that same model space. Hugging Face is the
current endpoint implementation, not a permanent architectural requirement.
This decision preserves the Phase 2 no-migration constraint.

The requested Qwen `text-embedding-v2` integration is incompatible with the
existing `vector(384)` column. Its documented output is 1536 dimensions; the
documented customizable models also do not list 384 as a supported dimension.
The user chose a compatible model instead of disabling the feature permanently.
We selected **sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2**,
served by a **dedicated Hugging Face Sentence Transformers sentence-embedding
endpoint** with sentence pooling. It produces 384-dimensional sentence vectors.
No endpoint has been provisioned or invoked.

Sources: [Qwen API contract](https://www.alibabacloud.com/help/en/model-studio/text-embedding-synchronous-api),
[model card](https://huggingface.co/sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2),
[Hugging Face endpoint tasks](https://huggingface.co/docs/inference-endpoints/en/supported_tasks).

Configure `EMBEDDING_PROVIDER=huggingface`, `HF_EMBEDDING_ENDPOINT`, and
`HF_EMBEDDING_API_KEY`. The endpoint must return a pooled vector or a one-vector
batch; token tensors are rejected. Deployment must pin the model artifact and
keep the same artifact for both corpus and query vectors. The provider's URL
alone cannot prove its deployed weights: this is an operator-controlled contract.

The existing merchant schema stores vectors without a model-provenance column.
Repository configuration alone cannot prove the origin of existing deployed vectors;
no production data inspection was performed. If provenance cannot be proved, regenerate
the corpus through controlled deployment/data maintenance before activation. Never
relabel existing vectors or rewrite them automatically at application startup.

Before semantic activation, inventory and regenerate any existing merchant vectors
with that exact model. This task does not rewrite data or make billable calls.
Only after the corpus is compatible, set
`EMBEDDING_CORPUS_MODEL=sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2`.
Until then generation through EmbeddingService is unavailable: no vector writes,
similarity queries, or fabricated confidence. Do not merely relabel old vectors.
For an empty vector corpus, compatibility can be attested before the first write.

The Qwen adapter remains separate from receipt AI and uses `qwen.api-key`,
`qwen.base-url`, and `qwen.embedding-model`. Selection fails at startup because
the documented dimensional contract is incompatible. Its adapter also rejects
non-384 outputs; it never truncates, pads, or substitutes mock vectors.
Explicit mock embeddings are restricted to nonproduction profiles.

All vectors are validated at generation and PostgreSQL similarity/write boundaries:
exactly 384 finite values, positive squared norm. Inputs are trimmed, nonblank,
at most 255 characters, with Unicode retained. Failure yields no semantic suggestion;
user preferences and exact/system merchant resolution continue normally.

## Deadlines, retries, and cancellation

| Operation | Bound | Safety lease default |
|---|---|---|
| Vision SDK RPC and blocking future | 25 s (configurable 1–30); SDK retries disabled | receipt 120 s |
| OCR service, including scheduler queue | 35 s | receipt 120 s |
| LLM HTTP generation, including one transient retry/wait/body | 30 s; Gemini configurable 1–30 | enclosing workflow |
| Receipt AI including initial + one repair generation | 65 s | receipt 120 s |
| Complete receipt OCR + AI portion | 95 s | receipt 120 s |
| Entire protected receipt operation, including database work | 110 s | receipt 120 s |
| Optional merchant embedding after receipt extraction | 15 s | remaining receipt margin |
| Statement parsing | 35 s | statement 300 s |
| Statement extraction, parsing, categorization before draft persistence | 240 s | statement 300 s |
| Gmail exchange / refresh / profile / list / fetch | 15 s each | sync 300 s |
| Entire Gmail sync including parsing and persistence | 240 s absolute | sync 300 s |
| Gmail AI parsing | 35 s | sync 300 s |
| Weekly narrative including fallback trigger | 35 s | insights 120 s |
| Embeddings | 15 s | semantic 30 s |
| Gmail revoke | existing privacy timeout (default 5 s) | privacy/disconnect workflow |

The governing hierarchy is provider deadline < logical operation deadline <
business/concurrency lease. For receipts: Vision 25 s < OCR + AI 95 s < protected
operation 110 s < lease 120 s. The 95-second budget accommodates Vision and Gemini's
initial generation plus one possible repair while remaining bounded. The final
10-second margin allows cancellation propagation, coroutine cleanup, exception
translation, resource cleanup, and lease release before lease expiry. The equivalent
statement/Gmail/insight/embedding margins serve the same purpose. Combined with the
actual RPC deadline, this prevents stale local provider work from crossing the lease
and permitting unintended overlapping/reentrant work; remote cancellation limitations
are described below. These are correctness budgets, not throughput targets.

HTTP clients use a 3 s connection timeout, a response/read timeout matching the
request setting, a bounded 1 MiB decoded body, and redirects disabled. The total
body-inclusive Mono deadline is distinct from the connector's read timeout.
The existing expensive-operation guard enforces outer deadlines (receipt110 s,
statement250 s, Gmail250 s, insights90 s, semantic20 s) including database work
before provider invocation. These bounds also apply when rate limiting is disabled.
Startup requires each lease to exceed its outer deadline plus a 5-second margin.
Vision receives the remaining monotonic deadline after scheduler queueing and caps
its actual gRPC call deadline and future wait to that remaining duration.
Receipt provider work finishes before pending persistence; confirmation writes
are not wrapped in provider retries.

Only one transient retry is allowed because external AI/OCR calls have cost, users
can retry later, and long retry chains consume safety leases and hide sustained
outages. Financial correctness takes precedence over maximizing request success.

One transient retry is permitted only after HTTP 408/429/502/503/504, for read or
transform calls. Status 500, 400, 401, 403, timeouts, and connection failures are
not retried. Reactor Netty's implicit TCP-abort retry is explicitly disabled. This deliberately avoids replay after ambiguous transport completion
or uncertain provider charges. OAuth exchange/refresh/profile and revoke do not
retry. Maximum generation count is two transport attempts per initial/repair
generation, within the same generation deadline and enclosing receipt budget.
JSON repair occurs once for JSON parsing/schema errors; financial validation errors
do not trigger repair. Successful malformed HTTP envelopes are not transport-retried.

The 2-second Retry-After cap is an in-request retry budget, not an expectation that
providers recover within two seconds. A longer requested delay, or one that cannot
fit the remaining safe budget, produces controlled 503 without sleeping. A later
user/request retry can recover without holding an expensive-operation lease meanwhile.

Retry-After accepts nonnegative delta seconds or an RFC 1123 HTTP date. Invalid or
greater-than-2-second values fail immediately; it is never shortened to retry
before the provider requested. A missing header uses 200–400 ms randomized delay.
The delay must leave at least 1 s in both the request and enclosing operation budgets, carried through Reactor context. The body-inclusive timeout
and enclosing operation cancel a wait that would cross the remaining budget.
Provider-specific retry bodies are deliberately discarded; no undocumented metadata
is interpreted. There is no circuit-breaker dependency.

Structured coroutine deadlines propagate parent cancellation and wait for coroutine
cleanup. WebClient subscription cancellation reaches Reactor Netty. Vision executes
on boundedElastic, cancels its future on interruption/timeout, has real GAX RPC and
total deadlines, and reuses/closes one application client. Client construction and
credential-file parsing happen at startup for selected Vision. Production requires
a readable valid Google credential file, without a billable OCR probe. Remote
providers may still finish already-accepted work after disconnect; a local cancellation
does not prove remote nonexecution or reverse provider billing.

The Python sidecar bounds uploads/pixels/upscaling, verifies images before native
processing, uses 10-second Tesseract subprocess limits and a 20-second Google RPC
deadline, validates selected Google service-account credentials at startup without an RPC, closes its Google transport, and dispatches blocking processing off ASGI.
Native image preprocessing cannot be forcibly cancelled inside a worker thread;
allocation bounds and the backend's HTTP/operation deadlines contain normal failures.

## Response and error contracts

OcrService validates text length, UTF-8 encodability, controls, and finite range-checked
confidence independently of the adapter. Unknown Vision confidence is nullable
internally and becomes the existing numeric contract's conservative review signal
0, never a claim of perfect confidence. Missing/blank receipt text remains an input/
review failure. Sidecar 413/415/422 image failures also retain the receipt input-error category. Low confidence forces downstream review and low trust.

Gemini/Qwen JSON mode and Claude prompt-only JSON are not strict structured-output
guarantees. Every result is locally parsed and validated. Intentional JSON fences
are supported for Gemini/Claude; surrounding prose and trailing documents are rejected.
Raw item decimals are validated before deriving rounded unit prices. Existing financial
policies remain in place; strings, lists, dates, totals, currencies and quantities are
bounded/validated before receipt persistence. A missing merchant remains reviewable.

| Failure | Internal classification | API | Retry |
|---|---|---|---|
| 400 upstream | ProviderFailure unavailable; OAuth reauthentication | 503; OAuth existing Gmail connection 422 | no |
| 401 / 403 upstream | ProviderFailure reauth-required; Google OAuth/messages become GmailConnectionException | 503 generic AI; existing Gmail connection 422 | no |
| 408 / 429 / 502 / 503 / 504 | ProviderFailure unavailable | 503 | once when allowed and within budget |
| 500 upstream | ProviderFailure unavailable | 503 | no |
| timeout | ProviderFailure timeout | 503 | no |
| connection failure | ProviderFailure unavailable | 503 | no |
| malformed or empty 2xx envelope | ProviderFailure invalid-response | 503 | no |
| invalid model JSON | explicit Gemini/Claude repair, then invalid-response | 503 after exhaustion | no transport retry |
| invalid extracted statement/email fields | ProviderFailure invalid-response | 503 | no |
| receipt financial-domain validation / invalid image | existing receipt/financial validation | existing 422 | no |
| obvious selected configuration failure | startup exception naming property only | app fails startup | no |

The API envelope is unchanged. Provider outages, timeouts, and malformed upstream
responses use HTTP 503 with the provider-neutral `ERR_SERVICE_UNAVAILABLE_503`.
This adds one ErrorCode enum value; OpenAPI and the frontend generated contract are
regenerated only as required by that addition. Domain validation retains existing 4xx
codes, and invalid selected configuration fails startup. No vendor codes,
upstream bodies, request URLs, credentials, or source documents are public messages.
ProviderFailure intentionally retains no upstream cause. Insight fallback logs no
exception message. Gemini keys use a header, not a URL query. Revocation retains its
separate privacy outcome taxonomy and redacted logging.

Provider success persists only pending proposals. Transaction confirmation, deletion
guards, source uniqueness/idempotency, and database transactions are unchanged. Gmail
may persist valid pending proposals before a later sync failure; retries deduplicate
durably. It processes at most 50 recent messages across at most 10 pages per sync,
preserving the existing bounded recent-message scope rather than promising full backfill.

## Review artifacts and verification

- [Complete provider matrix](PROVIDER_MATRIX.csv)
- [Complete configuration matrix](PROVIDER_CONFIGURATION_MATRIX.csv)
- [Baseline-to-target failure translation matrix](PROVIDER_STATUS_MATRIX.csv)
- Tests use local fake HTTP servers, fake providers, fake SDK detectors, and virtual
  time. No live inference/OAuth/revocation requests are approved or performed.
- Required commands: `./gradlew clean test`, `./gradlew databaseIntegrationTest`,
  `./gradlew redisIntegrationTest`, `./gradlew exportOpenApi`, `./gradlew evaluateHst`,
  `python3 -m pytest services/ocr/test_main.py -q`.
- The final amendment updates only the frontend generated error-code contract and
  OpenAPI provenance. Run frontend tests/build and contract verification after generation.
  See the final implementation report for actual command results.

## Model reproducibility

Gemini configuration retains `gemini-flash-lite-latest`; no approved stable replacement
was supplied. A provider `latest` alias may change independently of a Duit deployment,
so identical application versions do not guarantee identical model behavior. Local
validation remains mandatory. Pinning a reviewed model target is a later configuration
decision, not an Item 8 closure blocker.
