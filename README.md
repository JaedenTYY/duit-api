# Duit API

Reactive Kotlin backend for Duit, an AI-assisted personal finance application.
It owns authentication, financial persistence, receipt extraction,
transactions, insights, anomalies, goals, tax summaries, and draft bill
creation.

## Technology

- Kotlin 1.9 and Java 21
- Spring Boot 3.2 and WebFlux
- Kotlin coroutines over Reactor
- Spring Data R2DBC with PostgreSQL
- TimescaleDB for transaction time-series data
- pgvector for merchant similarity
- Redis for caching and token-blocklist operations
- Flyway for startup-time schema migration
- Google Cloud Vision and Gemini for receipt extraction

## Current capabilities

- JWT registration, login, logout, and Redis-backed token revocation
- Reactive transaction CRUD and cursor-based transaction pagination
- Receipt OCR, structured extraction, pending review, and transaction
  confirmation
- Merchant canonicalization and category assignment
- Monthly summaries, tax summaries, insights, and anomaly alerts
- Budget and savings goals
- Atomic draft-bill creation from receipt line items
- Prometheus-compatible actuator metrics and health endpoints

## Non-negotiable engineering constraints

- **Reactive request paths:** controllers, services, and repositories use
  suspending functions, `Flow`, R2DBC, and WebClient. Do not introduce JDBC/JPA
  calls, `block()`, or `Thread.sleep` into request handling.
- **Blocking isolation:** synchronous SDK work must run on an explicitly bounded
  scheduler. Google Vision is currently isolated with
  `Schedulers.boundedElastic()`.
- **Money precision:** PostgreSQL monetary columns use `NUMERIC(12,4)` and
  Kotlin uses `BigDecimal`.
- **Time-series pagination:** transaction hypertable reads use a `(time, id)`
  cursor rather than `OFFSET`.
- **Server authority:** PostgreSQL is the source of truth. Clients cannot assign
  trusted ownership or persisted IDs.
- **No payment processing:** Duit does not generate, forward, or validate
  payment QR payloads.

## System architecture

```mermaid
flowchart TB
    Client["duit-web or API client"]

    subgraph API["Spring WebFlux application"]
        Security["Reactive JWT security"]
        Controllers["Coroutine controllers"]
        Services["Domain services"]
        Repositories["Coroutine R2DBC repositories"]

        subgraph Bill["Bill module"]
            BillController["BillController"]
            BillService["BillService"]
            OCR["ExpenseOcrService"]
            Mapper["ReceiptToBillMapper"]
            Persistence["BillPersistenceService"]
            BillRepos["Bill and BillItem repositories"]
        end
    end

    Vision["Google Cloud Vision"]
    Gemini["Gemini API"]
    Redis[("Redis")]
    Postgres[("PostgreSQL")]
    Timescale["TimescaleDB"]
    Vector["pgvector"]
    Flyway["Flyway via JDBC at startup"]

    Client --> Security
    Security --> Controllers
    Controllers --> Services
    Services --> Repositories
    Repositories -->|"R2DBC"| Postgres
    Security --> Redis

    BillController --> BillService
    BillService --> OCR
    OCR -->|"bounded-elastic blocking boundary"| Vision
    OCR -->|"non-blocking WebClient"| Gemini
    BillService --> Mapper
    BillService --> Persistence
    Persistence --> BillRepos
    BillRepos -->|"R2DBC transaction"| Postgres

    Postgres --- Timescale
    Postgres --- Vector
    Flyway --> Postgres
```

Flyway is the only JDBC-based database path and runs during application startup.
Request handling uses R2DBC. Blocking Google Vision SDK work is isolated on
Reactor's bounded-elastic scheduler; WebClient and database operations remain
non-blocking.

## Request lifecycle

```mermaid
sequenceDiagram
    actor Client
    participant Security as Reactive Security Filter
    participant Controller
    participant Service
    participant Repository as Coroutine Repository
    participant R2DBC
    participant DB as PostgreSQL

    Client->>Security: HTTP request with bearer token
    Security->>Security: Validate JWT and Redis revocation state
    Security->>Controller: Principal is authenticated user UUID
    Controller->>Service: Validated DTO or multipart bytes
    Service->>Repository: Domain operation
    Repository->>R2DBC: Reactive SQL
    R2DBC->>DB: Query or transaction
    DB-->>R2DBC: Rows
    R2DBC-->>Service: Suspended result or Flow
    Service-->>Controller: Response DTO
    Controller-->>Client: ApiResponse or ApiError
```

Ownership comes from the authenticated principal. Endpoints must not trust a
client-supplied user ID for owner-scoped resources.

## Receipt-to-bill sequence

```mermaid
sequenceDiagram
    actor User
    participant Controller as BillController
    participant Service as BillService
    participant OCR as ExpenseOcrService
    participant Vision as Google Vision
    participant Gemini
    participant Mapper as ReceiptToBillMapper
    participant Persistence as BillPersistenceService
    participant DB as PostgreSQL

    User->>Controller: Multipart image with bearer token
    Controller->>Service: createFromReceipt(userId, bytes)
    Service->>OCR: parse(bytes)
    OCR->>Vision: Text detection on bounded-elastic
    Vision-->>OCR: Raw receipt text
    OCR->>Gemini: Structured extraction via WebClient
    Gemini-->>OCR: ParsedReceipt JSON
    OCR-->>Service: ParsedReceipt
    Service->>Mapper: Validate and map
    Mapper-->>Service: BillDraft with currency and items
    Service->>Persistence: save(owner, draft)
    Note over Persistence,DB: Reactive transaction begins here
    Persistence->>DB: INSERT bill
    Persistence->>DB: INSERT all bill items
    DB-->>Persistence: Persisted aggregate
    Note over Persistence,DB: Commit only after every item succeeds
    Persistence-->>Controller: BillResponse
    Controller-->>User: 201 ApiResponse with nested items
```

OCR and mapping occur before the database transaction starts. This avoids
holding a database connection while external services respond. A child-insert
failure rolls back the bill and every earlier child insert.

## Module layout

```text
src/main/kotlin/com/duit/
├── auth/           JWT authentication and token lifecycle
├── bill/           Receipt mapping, bill persistence, API, and DTOs
├── receipt/        OCR extraction and transaction-confirmation workflow
├── transaction/    Transaction persistence and cursor-based reads
├── anomaly/        Anomaly alerts
├── insight/        Generated financial insights
├── goal/           Budget and saving goals
├── tax/            Business-expense summaries
├── merchant/       Merchant matching and vector-backed data
├── category/       Transaction categories
├── config/         R2DBC and reactive security configuration
└── common/         API envelope and exception handling
```

## HTTP API

Backend routes intentionally do not share a global `/api` prefix. During
frontend development, Vite exposes `/api/*` and strips `/api` before forwarding
to this service.

| Method | Backend path | Authentication | Purpose |
| --- | --- | --- | --- |
| `POST` | `/auth/register` | Public | Register an account |
| `POST` | `/auth/login` | Public | Issue a JWT |
| `POST` | `/auth/logout` | Bearer token | Revoke the current token |
| `GET` | `/transactions` | Required | Cursor-based transaction list |
| `GET` | `/transactions/{id}` | Required | Fetch an owned transaction |
| `POST` | `/transactions` | Required | Create a transaction |
| `PATCH` | `/transactions/{id}` | Required | Update an owned transaction |
| `DELETE` | `/transactions/{id}` | Required | Delete an owned transaction |
| `GET` | `/transactions/summary/monthly` | Required | Monthly spending summary |
| `POST` | `/receipt/upload` | Required | Extract a receipt for transaction review |
| `POST` | `/receipt/confirm` | Required | Confirm extraction as a transaction |
| `GET` | `/receipt/pending` | Required | Stream pending extractions |
| `POST` | `/bills/from-receipt` | Required | Create a draft bill and nested items |
| `GET` | `/categories` | Required | List categories |
| `GET` | `/merchants/search` | Required | Search merchants |
| `GET` | `/anomalies` | Required | List anomaly alerts |
| `POST` | `/anomalies/{alertId}/resolve` | Required | Resolve an anomaly |
| `GET` | `/insights` | Required | List generated insights |
| `GET` | `/tax/summary` | Required | Annual tax summary |
| `GET` | `/goals` | Required | List goals |
| `POST` | `/goals` | Required | Create a goal |
| `DELETE` | `/goals/{id}` | Required | Delete a goal |
| `GET` | `/api/ping` | Public | Lightweight API ping |
| `GET` | `/actuator/health` | Public | Spring health endpoint |

### Response envelope

Successful object responses generally use:

```json
{
  "data": {},
  "meta": {
    "timestamp": "2026-07-04T00:00:00Z",
    "requestId": "uuid"
  }
}
```

Handled failures use:

```json
{
  "error": {
    "code": "INVALID_BILL_RECEIPT",
    "message": "Receipt line item 1 total is inconsistent",
    "requestId": "uuid"
  }
}
```

The global exception handler maps validation, authentication, transaction,
receipt, bill upload, OCR, and bill-mapping failures to stable error codes.

## Database model

```mermaid
erDiagram
    USERS ||--o{ TRANSACTIONS : owns
    USERS ||--o{ BILLS : owns
    BILLS ||--|{ BILL_ITEMS : contains
    MERCHANTS ||--o{ TRANSACTIONS : categorizes
    CATEGORIES ||--o{ TRANSACTIONS : classifies

    BILLS {
        uuid id PK
        uuid owner_user_id FK
        text merchant_name
        numeric total_amount
        char currency
        text status
        timestamptz created_at
        timestamptz updated_at
    }

    BILL_ITEMS {
        uuid id PK
        uuid bill_id FK
        text name
        numeric quantity
        numeric unit_price
        numeric line_total
        timestamptz created_at
    }
```

Financial columns use PostgreSQL `NUMERIC`, never floating-point types.
`transactions` are stored as a TimescaleDB hypertable. Bill deletion cascades
to its items.

## Schema migrations

Flyway migrations live in `src/main/resources/db/migration`:

| Version | Purpose |
| --- | --- |
| V1 | Enable pgcrypto, pgvector, and TimescaleDB |
| V2 | Create users, categories, merchants, transaction hypertable, and insights |
| V3 | Add receipt extraction persistence |
| V4 | Add business/tax flags |
| V5 | Add goals |
| V6 | Add bills and bill items |
| V7 | Add `CHAR(3) NOT NULL DEFAULT 'MYR'` bill currency |

Flyway uses JDBC during startup because Flyway is migration tooling, not a
request-path repository. Application reads and writes remain R2DBC.

Do not edit an applied migration. Add the next sequential migration so existing
environments can advance safely.

## Local development

Prerequisites:

- Java 21
- Docker Engine or Docker Desktop
- Google Cloud credentials and a Gemini key for real OCR requests

Start PostgreSQL and Redis:

```bash
docker compose up -d
```

Start the API:

```bash
./gradlew bootRun
```

The default local API address is `http://localhost:8080`.

## Configuration

Prefer environment variables over checked-in secrets:

| Variable | Purpose | Local default |
| --- | --- | --- |
| `DATABASE_URL` | R2DBC PostgreSQL URL | `r2dbc:postgresql://localhost:5432/duit` |
| `JDBC_DATABASE_URL` | Flyway JDBC URL | `jdbc:postgresql://localhost:5432/duit` |
| `DATABASE_USER` | PostgreSQL user | `duit` |
| `DATABASE_PASSWORD` | PostgreSQL password | `duit_dev` |
| `REDIS_HOST` | Redis host | `localhost` |
| `REDIS_PORT` | Redis port | `6379` |
| `JWT_SECRET` | JWT signing secret | Development-only fallback |
| `JWT_EXPIRY` | Token lifetime in seconds | `86400` |
| `GEMINI_API_KEY` | Structured receipt extraction | `mock-key` |
| `GOOGLE_APPLICATION_CREDENTIALS` | Path to Google service-account JSON | None |

The default JWT and Gemini values only allow the application to start; they are
not production credentials. Real receipt extraction requires valid provider
configuration.

`application-local.yml`, credential JSON, logs, and `.env` files are ignored by
Git. Never commit or print their contents.

## Running a receipt-to-bill request

The endpoint accepts multipart field `file`:

```bash
curl \
  -X POST http://localhost:8080/bills/from-receipt \
  -H "Authorization: Bearer $DUIT_TOKEN" \
  -F "file=@/path/to/receipt.jpg"
```

The response contains the persisted bill and nested items. Ownership is derived
from the JWT principal. OCR/mapping happens before the R2DBC transaction;
inserting the bill and all items happens atomically inside it.

## Running tests

Prerequisites:

- Java 21
- Docker Engine or Docker Desktop 25+ running locally

Run the complete unit and integration test suite with one command:

```bash
./gradlew test
```

No local PostgreSQL configuration or manual Compose startup is required.
Testcontainers starts an isolated
`timescale/timescaledb-ha:pg16.13-ts2.26.4` database, supplies its JDBC
connection to Flyway and its R2DBC connection to the application, then removes
the container after the test run.

The test classpath pins Docker API 1.44 because Docker Engine 29 no longer
accepts the older API requested by Spring Boot 3.2's managed Testcontainers
version.

To run only the database-free OCR-to-bill mapper tests:

```bash
./gradlew test --tests com.duit.bill.ReceiptToBillMapperTest
```

The complete suite verifies migrations through V7, bill/item persistence,
transaction rollback, typed OCR/mapping failures, and the authenticated
multipart endpoint.

### Test layers

| Layer | Examples | External dependency |
| --- | --- | --- |
| Pure unit | `ReceiptToBillMapperTest` | None |
| Application context | Flyway version and bean wiring | Testcontainers Docker |
| Integration | Repositories, rollback, multipart endpoint | Testcontainers Docker |
| Manual acceptance | Real Google Vision/Gemini receipt | Provider credentials |

The integration suite mocks OCR provider output because database and HTTP
behavior should be deterministic. A separate credential-backed manual check
validates actual provider extraction.

## Adding a backend feature

1. Add a forward-only Flyway migration when persistence changes.
2. Model money with `BigDecimal` and `NUMERIC(12,4)`.
3. Use `CoroutineCrudRepository` or the existing reactive `DatabaseClient`
   pattern—never JPA/JDBC for request-path access.
4. Keep external calls outside database transactions.
5. Put multi-row writes behind a coroutine-aware reactive transaction.
6. Add typed domain failures and map them in `GlobalExceptionHandler`.
7. Update the corresponding TypeScript contract in `duit-web`.
8. Add unit and Testcontainers integration coverage.
9. Run `./gradlew test` and `npm run build` in the frontend.

## Troubleshooting

### Tests cannot find Docker

Start Docker Desktop or the Docker daemon, then verify `docker info` succeeds.
The test classpath uses Docker API 1.44 for compatibility with Docker Engine 29,
so Docker 25+ is required.

### Flyway fails during application startup

- Confirm PostgreSQL is healthy with `docker compose ps`.
- Confirm `JDBC_DATABASE_URL` uses `jdbc:postgresql:`, not `r2dbc:postgresql:`.
- Use the TimescaleDB image from `docker-compose.yml`; generic PostgreSQL images
  may not contain both TimescaleDB and pgvector.

### R2DBC cannot connect while Flyway succeeds

Flyway and the application use different URL formats. Check `DATABASE_URL`
separately and ensure it begins with `r2dbc:postgresql:`.

### Receipt OCR fails

- Verify `GOOGLE_APPLICATION_CREDENTIALS` points to a readable service-account
  file.
- Verify `GEMINI_API_KEY` is configured.
- Confirm the upload is an image and does not exceed the 20 MB codec limit.
- Check the typed API error before inspecting provider logs.

### A reactive endpoint becomes slow under load

Search the full call chain for blocking SDK, filesystem, JDBC, `block()`, or
`Thread.sleep` usage. Isolate unavoidable blocking operations on bounded
elastic; do not move already-reactive R2DBC or WebClient work there.

## Security and compliance boundaries

- JWT ownership is derived server-side from the authenticated principal.
- Logout revocation state is stored in Redis.
- Passwords, JWT secrets, provider keys, receipt bytes, and raw OCR content must
  not be logged.
- CORS is currently configured for local frontend origins and must be reviewed
  for deployment.
- Receipt images and OCR results are personal financial data and should follow
  Malaysian PDPA minimization and retention principles.
- Duit displays only user-provided payment-instrument images in later phases; it
  does not generate or process DuitNow payment payloads.

## Current split-bill scope

Phase 1 creates owner-authenticated draft bills with one currency per bill.
Anonymous sharing, participants, claiming, live updates, DuitNow QR display,
and payment reconciliation remain intentionally outside this release.

The remaining Phase 1 acceptance step is a real credential-backed upload through
`duit-web` followed by visual comparison with the source receipt.
