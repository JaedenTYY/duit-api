# Test Quality Guide

Duit's backend tests are organized around regression-critical invariants rather than a repository-wide coverage percentage.

## Suite Boundaries

- `./gradlew test` runs ordinary unit, service, controller, contract, architecture, OCR provider, and pure-domain policy tests. It excludes tests tagged `database-integration` and `redis-integration`.
- `./gradlew databaseIntegrationTest` runs PostgreSQL/Testcontainers tests against the Flyway schema. These tests must fail loudly if Docker or PostgreSQL is unavailable in CI.
- `./gradlew redisIntegrationTest` runs Redis/Testcontainers tests for rate-limit and session behavior. These tests must fail loudly if Redis cannot start in CI.
- `./gradlew evaluateHst` plus `./scripts/verify-hst-evaluation.sh` protects the deterministic HST baseline.
- OCR Python tests live with the OCR evaluation assets and should be run as part of the existing OCR verification path.

## Disabled-Test Policy

Critical regression tests must not be disabled with JUnit `@Disabled` or `@Ignore`. The backend architecture fitness suite scans first-party Kotlin tests for those annotations. If a future non-critical disabled test is genuinely needed, add a narrow allowlist with a written rationale rather than weakening the rule globally.

## Privacy Lifecycle Registry

`AccountDeletionDatabaseIntegrationTest` contains a test-owned personal-data table registry. It classifies current persistence tables as account root, direct user-owned, indirect cascade-owned, deletion-only infrastructure, or global/shared data.

When adding a new persisted user-owned table, update the registry deliberately and review:

- privacy export inclusion or documented exclusion;
- account deletion behavior;
- retention/reconciliation behavior;
- backup/restore expectations;
- whether other users' data remains preserved.

The registry is not a runtime API. It is a CI fitness function for future omissions.

## Deterministic Property-Style Tests

Split allocation and financial decimal policies use deterministic generated cases with fixed seeds. These are not mutation or QuickCheck-style shrinking tests. On failure, keep seed and case-index diagnostics in assertion messages so the failure can be reproduced.

Do not add repository-wide mutation testing or arbitrary global coverage thresholds unless a future audit finds a higher-severity gap that justifies the runtime and dependency cost.
