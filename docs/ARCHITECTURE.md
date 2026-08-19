# Duit Architecture

## Backend

Duit API is a modular monolith: one Spring Boot WebFlux deployable, one Gradle
application module, and package-level feature boundaries. A feature package owns
its controllers, application services, domain policy, persistence access, and
provider adapters unless a documented cross-cutting exception applies.

The intended direction is:

```text
HTTP controllers
  -> feature application services
  -> feature domain policy and persistence
```

Cross-feature work should call another feature's application service or a narrow
port. It should not reach directly into another feature's repository.

`financial` is the shared financial kernel. It owns decimal parsing, scale
rules, supported currencies, rounding, MYR conversion policy, percentages, and
reporting-period time-zone policy. Feature packages may depend on it; it must
not depend on feature packages.

`common` owns HTTP response envelopes, request correlation, stable error codes,
and central exception-to-HTTP translation. `GlobalExceptionHandler` is an
intentional modular-monolith exception because it references feature exceptions
only to translate them to the public API contract. Domain rules do not belong in
`common`.

`privacy` is a privileged lifecycle orchestrator. Export and deletion must know
which persisted user-owned data exists, but this privilege is limited to privacy
export, account deletion, retention, and recovery lifecycle behavior. Do not
route privacy deletion/export through every feature service if that would weaken
atomic deletion or data-subject-right guarantees.

Provider interfaces live with the feature that consumes them unless multiple
features genuinely share the same provider contract. Blocking provider SDK work
must stay isolated from WebFlux event-loop paths, typically with bounded elastic
scheduling.

Synchronous transactional workflows are correctness boundaries. In particular:

- manual transaction creation includes durable idempotency, ledger persistence,
  merchant preference handling, and synchronous post-write processing;
- receipt confirmation owns receipt locking, terminal-state protection, and item
  linkage while transaction owns ledger creation and response enrichment;
- statement and Gmail confirmation retain source-specific identity and terminal
  semantics while sharing transaction-owned ledger creation;
- bill allocation, paid snapshots, allocationVersion CAS, guest tokens, and
  exact arithmetic remain owned by the bill package.

## Frontend

Duit Web treats Pinia state as a cache of backend state. The backend remains the
authority for money, FX, split allocation, transaction state transitions,
settlement state, and idempotent business effects.

The intended direction is:

```text
views and components
  -> feature stores or composables
  -> generated API or approved feature API wrapper
  -> Orval mutator
  -> shared Axios transport
  -> HTTP
```

Components and views should not import raw Axios, the shared `api` instance, or
handwritten endpoint paths. Generated API code must not import stores, views, or
components.

Handwritten types are allowed for form state, UI view models, and presentation
state. API transport models that exist in `src/api/generated` should use the
generated contract types instead of duplicating backend DTOs by hand.

## Cross-Repository Boundary

The backend and frontend are separate deployable repositories. OpenAPI is the
contract boundary. Frontend code must not depend on backend package names,
repository classes, table names, provider implementation names, undocumented
enum values, or database rounding internals.

## Personal Data Checklist

Any new persisted user-owned data must be reviewed for:

- privacy export;
- account deletion;
- retention/deletion reconciliation;
- backup and restore contracts.

This checklist applies even when the new data is stored in an existing feature
package.
