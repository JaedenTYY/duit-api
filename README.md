# Duit API

Production deployment to an Azure Ubuntu VM is documented in
[`docs/AZURE_DEPLOYMENT.md`](docs/AZURE_DEPLOYMENT.md).
JWT lifecycle, safe error handling, and request correlation are documented in
[`docs/AUTHENTICATION_AND_REQUEST_CORRELATION.md`](docs/AUTHENTICATION_AND_REQUEST_CORRELATION.md).
Distributed limits, operational quotas, concurrency leases, and proxy trust are
documented in
[`docs/RATE_LIMITING_AND_ABUSE_PROTECTION.md`](docs/RATE_LIMITING_AND_ABUSE_PROTECTION.md).
Dependency integrity, SBOMs, scanning, and update policy are documented in
[`docs/SUPPLY_CHAIN_SECURITY.md`](docs/SUPPLY_CHAIN_SECURITY.md).

`duit-api` is the Kotlin Spring Boot WebFlux backend for Duit, an AI-assisted
personal finance application for Southeast Asian users. It owns authentication,
financial data persistence, receipt extraction, statement import, anomaly
scoring, insights, merchant/category intelligence, and bill-splitting APIs.

The API is the source of truth. The frontend may cache responses, but all
authorization, validation, monetary calculations, and persistence decisions must
be enforced here.

## Tech Stack

- Kotlin 1.9.25 and Java 21
- Spring Boot 3.5 WebFlux
- Spring Security with JWT bearer authentication
- R2DBC PostgreSQL for non-blocking request-path database access
- Flyway migrations for schema management
- PostgreSQL with TimescaleDB and pgvector extensions
- Reactive Redis for cache/pub-sub integration
- Google Cloud Vision, Gemini, Claude, Qwen, and Hugging Face provider integrations
- [Provider correctness, configuration, deadlines, and activation requirements](docs/PROVIDER_CORRECTNESS.md)
- Springdoc OpenAPI for API documentation and frontend code generation
- JUnit 5, Reactor Test, MockK, and Testcontainers for tests

## Architecture

```mermaid
flowchart LR
    Client["duit-web / mobile shell"]

    subgraph API["duit-api"]
        Security["Spring Security + JWT"]
        Controllers["WebFlux Controllers"]
        Services["Domain Services"]
        Repositories["Reactive R2DBC Repositories"]
        Errors["Global ApiResponse Error Mapping"]
        Providers["OCR / AI / Embedding Providers"]
    end

    Postgres[("PostgreSQL + TimescaleDB + pgvector")]
    Redis[("Redis")]
    Vision["Google Vision"]
    LLM["Gemini / Claude / Qwen"]
    OpenApi["/v3/api-docs"]

    Client --> Security
    Security --> Controllers
    Controllers --> Services
    Services --> Repositories
    Services --> Providers
    Services --> Redis
    Repositories --> Postgres
    Providers --> Vision
    Providers --> LLM
    Controllers --> Errors
    Controllers --> OpenApi
```

### Reactive Boundary

Controllers and services should expose `Mono`, `Flux`, or `suspend` APIs that
bridge cleanly into Reactor. Do not introduce blocking JDBC, blocking HTTP
clients, or `Thread.sleep` on WebFlux request threads.

When a provider library is blocking, isolate it explicitly on Reactor
`boundedElastic`. The Google Cloud Vision SDK and PDF parsing paths are examples
of this boundary because those libraries do not provide native reactive APIs.

## Request Lifecycle

```mermaid
sequenceDiagram
    participant Client as Client
    participant Security as SecurityWebFilterChain
    participant Controller as Controller
    participant Service as Service
    participant Repo as R2DBC Repository
    participant DB as PostgreSQL
    participant Error as Global Error Handler

    Client->>Security: HTTP request with optional bearer token and X-Request-ID
    Security->>Controller: Authenticated principal or anonymous route
    Controller->>Service: Validate request DTO and call domain method
    Service->>Repo: Reactive query or write
    Repo->>DB: Non-blocking R2DBC operation
    DB-->>Repo: Row stream/result
    Repo-->>Service: Mono/Flux
    Service-->>Controller: Domain DTO
    Controller-->>Client: Correlated ApiResponse success

    alt Exception
        Controller->>Error: Exception propagated
        Error-->>Client: Correlated ApiResponse error with ErrorCode enum
    end
```

Every handled request has one authoritative UUID request ID. A valid incoming
`X-Request-ID` is preserved; absent or malformed values are replaced. The same
ID is returned in the response header, response envelope, and completion log.

## Domain Modules

| Package | Responsibility |
| --- | --- |
| `auth` | Registration, login, password verification, JWT issuing |
| `config` | Security, R2DBC, OpenAPI, and local credential loading |
| `common` | Shared API response and centralized exception mapping |
| `transaction` | Transaction CRUD, summaries, and category assignment |
| `category` | Category lookup and defaults |
| `receipt` | Receipt upload, OCR, AI extraction, and receipt item storage |
| `statement` | Bank statement import and parsing |
| `merchant` | Global merchant baselines, semantic matching, and owner-scoped category preferences |
| `anomaly` | Per-user Streaming Half-Space Trees scoring, explanations, alerts, and sparse model state |
| `insight` | Weekly insight generation and AI narrative providers |
| `bill` | Bill creation, item sharing, payment QR profile display |
| `gmail` | Gmail e-receipt ingestion support |
| `health` | Runtime health checks |

## Database Design

Flyway migrations live in `src/main/resources/db/migration/`.

```mermaid
erDiagram
    USERS ||--o{ TRANSACTIONS : owns
    USERS ||--o{ RECEIPT_EXTRACTIONS : uploads
    USERS ||--o{ BILLS : creates
    CATEGORIES ||--o{ TRANSACTIONS : classifies
    RECEIPT_EXTRACTIONS ||--o{ RECEIPT_ITEMS : contains
    BILLS ||--o{ BILL_ITEMS : contains
    BILLS ||--o{ BILL_PARTICIPANTS : includes
    BILL_ITEMS ||--o{ BILL_ITEM_CLAIMS : claimed_by

    USERS {
        uuid id
        text email
        text full_name
    }
    TRANSACTIONS {
        uuid id
        uuid user_id
        numeric amount
        timestamptz transaction_date
    }
    RECEIPT_EXTRACTIONS {
        uuid id
        uuid user_id
        text status
    }
    RECEIPT_ITEMS {
        uuid id
        uuid receipt_extraction_id
        uuid transaction_id
        numeric quantity
        numeric unit_price
    }
    BILLS {
        uuid id
        uuid owner_id
        numeric subtotal
        numeric tax
        numeric total
    }
```

Money columns use `NUMERIC(12,4)`. Do not use floating-point types for monetary
values. Time-series transaction queries should use cursor-based pagination
rather than `OFFSET` against hypertables.

The receipt item migration intentionally stores `transaction_id` without a
foreign key to the `transactions` hypertable. TimescaleDB has stricter
constraints for foreign keys involving hypertables, and the application layer
should validate associations instead of introducing a migration that fails CI or
deployment.

## Streaming anomaly detection

Production anomaly scoring uses an independently implemented ensemble of
Streaming Half-Space Trees based on Tan, Ting, and Liu (IJCAI 2011). Trees are
fixed and data-independent; per-user JSONB stores sparse reference/latest node
masses rather than a complete tree graph. The first complete window is a
cold-start learning period, and every later transaction is scored before its
mass updates the model.

The API-visible value is a bounded anomaly score, not a fraud probability.
Implementation details, feature ordering, configuration, legacy rebuilding,
limitations, and the deterministic evaluation command are documented in
[`docs/STREAMING_HALF_SPACE_TREES.md`](docs/STREAMING_HALF_SPACE_TREES.md).

## Installation

Prerequisites:

- Java 21
- Docker or a local PostgreSQL instance with TimescaleDB and pgvector available
- Redis
- npm/Node only if you are also regenerating the frontend client from OpenAPI

Install dependencies and run tests:

```bash
./gradlew test
```

Create ephemeral local-only authentication settings once per shell, then start
the API. These values are not production credentials and must not be committed:

```bash
export JWT_SECRET="$(openssl rand -hex 32)"
export JWT_EXPIRY=900
export JWT_ISSUER=http://localhost:8080
export JWT_AUDIENCE=duit-web-local
export REFRESH_SESSION_KEY_SECRET="$(openssl rand -hex 32)"
export REFRESH_RETRY_ENCRYPTION_KEY="$(openssl rand -base64 32)"
export CORS_ALLOWED_ORIGINS=http://localhost:5173
SPRING_PROFILES_ACTIVE=local \
./gradlew bootRun
```

The local profile keeps local database and Redis defaults, but it does not force
mock receipt extraction. Receipt upload and split-bill receipt parsing use the
providers configured in `credentials.json` or environment variables.

### Start the full local stack with Compose

Clone `duit-api` and `duit-web` as adjacent directories. From `duit-api`:

```bash
docker compose -f docker-compose.dev.yml up --build
```

Open **http://localhost:5173**. PostgreSQL and Redis are private to this Compose
project. Flyway runs against its separate local database volume. The API
and web ports are bound to loopback. These checked-in settings are for local
synthetic development only. Gmail and embeddings are disabled, and OCR and
generative AI fail explicitly without sending requests to live providers.
The API generates temporary authentication keys when it starts, so a restart
requires signing in again. Provider qualification uses its own approved
runtime and credentials.
Set `DUIT_WEB_DIR` to select an isolated frontend worktree.

## Local Credentials

For local development, create a private `credentials.json` from the example:

```bash
cp credentials.example.json credentials.json
```

`credentials.json` is gitignored and loaded automatically at startup. You can
use a different path:

```bash
CREDENTIALS_FILE=/absolute/path/to/credentials.json ./gradlew bootRun
```

Never commit provider keys, Google service account JSON files, JWT secrets, or
local Spring configuration files.

Privacy export, deletion, Gmail credential erasure, retention, guest data, and
provider-boundary behavior are documented in [`PRIVACY.md`](PRIVACY.md) and
[`docs/PRIVACY_AND_DATA_LIFECYCLE.md`](docs/PRIVACY_AND_DATA_LIFECYCLE.md).
They describe implemented behavior and limitations; they do not claim legal
compliance or immediate deletion from backups/providers.

## Provider Configuration

Google Vision OCR plus Gemini parsing:

```bash
OCR_PROVIDER=google-vision \
GOOGLE_APPLICATION_CREDENTIALS=/absolute/path/to/google-service-account.json \
AI_PROVIDER=gemini \
GEMINI_API_KEY=your_gemini_api_key \
GEMINI_MODEL=gemini-flash-lite-latest \
./gradlew bootRun
```

Qwen:

```bash
AI_PROVIDER=qwen \
QWEN_API_KEY=your_qwen_api_key \
QWEN_BASE_URL=https://dashscope-intl.aliyuncs.com/compatible-mode/v1 \
QWEN_MODEL=qwen-plus \
./gradlew bootRun
```

Claude:

```bash
AI_PROVIDER=claude \
CLAUDE_API_KEY=your_claude_api_key \
CLAUDE_MODEL=claude-sonnet-4-20250514 \
./gradlew bootRun
```

## OpenAPI

When the app is running, OpenAPI is available at:

```text
http://127.0.0.1:8080/v3/api-docs
```

The frontend stores a generated `openapi.json` snapshot and uses Orval to
generate typed API clients. Any DTO or endpoint change here should be reviewed
with the generated frontend diff.

## Verification

Run the backend CI gate locally:

```bash
./gradlew clean test
./gradlew redisIntegrationTest
./gradlew databaseIntegrationTest
./scripts/install-recovery-tools.sh build/recovery-tools
PATH="$PWD/build/recovery-tools/bin:$PATH" ./scripts/tests/backup-tools-test.sh
```

The synthetic destroy-and-restore drill is implemented by
`scripts/run-restore-drill.sh` and the pinned
`.github/workflows/backup-restore-drill.yml` workflow. Production backup,
Azure managed-identity upload, retention, restore safety, Redis invalidation,
privacy reconciliation and incident controls are documented in
[`docs/BACKUP_AND_DISASTER_RECOVERY.md`](docs/BACKUP_AND_DISASTER_RECOVERY.md)
and [`docs/INCIDENT_RESPONSE.md`](docs/INCIDENT_RESPONSE.md). RPO/RTO values in
that runbook are targets until a timed production-like drill proves them.

For API contract changes, also start the app and inspect:

```text
http://127.0.0.1:8080/v3/api-docs
```

For authentication and error-mapping changes, trigger invalid credentials and
confirm the response uses the standardized `ErrorCode` enum, such as
`ERR_AUTH_001` for invalid credentials.

## GitHub Workflow

The backend workflow runs on push and pull request:

```mermaid
flowchart LR
    Push["push / pull_request"] --> Tests["unit / Redis / PostgreSQL jobs"]
    Push --> Supply["SBOM + dependency + filesystem + container scans"]
    Push --> CodeQL["CodeQL Java/Kotlin"]
    Push --> Recovery["synthetic backup / destroy / restore drill"]
```

Keeping `./gradlew clean test` green locally is the best predictor that the
GitHub workflow will pass.

## Security Notes

- Backend authorization is authoritative; frontend guards are only UX.
- Do not generate, validate, or process DuitNow payment payloads.
- User-provided payment QR images may be stored/displayed, but payment rails are
  outside the app boundary.
- Receipt images, OCR text, statement content, JWTs, and provider keys are
  sensitive and must not be logged or committed.
