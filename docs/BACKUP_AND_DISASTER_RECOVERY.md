# Backup and disaster recovery

## Status, scope, and verified topology

This runbook defines repository-controlled recovery behavior for the V1–V11
schema. It does not claim that production RPO/RTO, legal compliance, Azure
resources, or deletion-aware recovery have been achieved. A production target
is achieved only after operators retain a timed, successful production restore
drill report and close the privacy gate described below.

The implemented production topology remains one Azure Ubuntu VM running
`docker-compose.prod.yml`: the API, a PostgreSQL 16.13 / TimescaleDB 2.26.4
container with `postgres_data`, Redis 7.2 with AOF `everysec` and `redis_data`,
optional OCR, and optional Caddy. The PostgreSQL image digest, Redis image
digest, volumes, private network, and health endpoints are explicit in
`docker-compose.prod.yml`. `docs/AZURE_DEPLOYMENT.md` describes Azure Static
Web Apps for the frontend and the single backend VM. No repository evidence
proves that Azure Database for PostgreSQL, Blob Storage, Key Vault, managed
identity, immutable storage, or cross-region replication is provisioned.

The repository now provides reproducible commands and templates. Cloud
resource creation, RBAC, key custody, systemd installation, alert routing, and
the first real drill are external manual prerequisites.

## State classification and recovery action

| State | Evidence | Classification | Recovery action |
|---|---|---|---|
| Users, transactions, insights, anomaly alerts/scores/models, receipts/items, payment QR profile metadata, bills/children, statements/rows, Gmail connections/extractions, preferences, categories, merchants, Flyway history | `src/main/resources/db/migration/V1` through `V11` | Authoritative PostgreSQL | Back up and restore |
| Encrypted Gmail refresh token representation | `V8__create_gmail_ereceipts.sql` | Authoritative local record, still dependent on provider state and encryption key | Restore database row; separately restore Gmail encryption key and validate/reconnect provider |
| Redis refresh families, consumed tokens, retry values, CSRF, JWT blocklist, rate limits, leases, duplicate keys, Gmail OAuth state, deletion markers | Session, rate-limit, Gmail and privacy code documented in `docs/SESSION_SECURITY.md`, `docs/RATE_LIMITING_AND_ABUSE_PROTECTION.md`, and `docs/PRIVACY_AND_DATA_LIFECYCLE.md` | Ephemeral/security state | Never restore; start empty and invalidate sessions |
| Privacy ZIPs | `PRIVACY_EXPORT_ROOT`, `privacy_exports` volume | Temporary personal-data export | Never back up; regenerate on a new authenticated request |
| Receipt images and statement documents | `docs/PRIVACY_AND_DATA_LIFECYCLE.md` | Request-memory only in V1–V11 | No file recovery; business records restore from PostgreSQL |
| `api_assets` volume | `docker-compose.prod.yml`; no V1–V11 committed write path | Reserved, currently non-authoritative | Do not claim recovery; inventory before any future feature uses it |
| QR image URL/payload | `V4__create_bill_splitting.sql` | PostgreSQL metadata/reference, not a generated payment instrument | Restored with PostgreSQL; an external URL can still be unavailable |
| Logs, build caches, temporary uploads | deployment and privacy docs | Ephemeral | Rebuild or discard; never include in a database backup |
| Google Vision, Gmail, Qwen, Gemini, Claude and OCR-sidecar state | `.env.production.example`, provider implementations | External provider state | Reconfigure credentials and reconcile provider availability manually |
| JWT, refresh HMAC/retry, Gmail encryption, database, provider and Azure credentials | `.env.production.example` | Secrets/configuration | Recover from the approved external secret system; never from backup artifacts |

The protected untracked profile-assets migration is not part of this topology.
The committed chain remains exactly V1–V11.

## Recovery objectives: targets, not guarantees

| Environment | RPO target | RTO target | Maximum backup age | Verification | Restore drill | Off-site copy | Retention target |
|---|---:|---:|---:|---|---|---|---|
| Current small production VM | 24 h | 4 h | 30 h | Every backup before upload and every upload by read-back | Monthly isolated production-like drill; weekly synthetic CI | Every successful backup | 7 daily, 4 weekly, 3 monthly; minimum 3 verified |
| Future scaled production | 15 min target using managed PITR/WAL plus verified logical export | 1 h | 20 min | Continuous/PITR monitoring plus daily logical verification | Monthly full and quarterly regional exercise | Continuous cross-failure-domain copy | Legal/cost-reviewed managed policy |
| Local development | Best effort | Best effort | None | On demand | On demand with synthetic data | None |
| CI | One synthetic test graph | 55-minute workflow timeout | Per PR and weekly | Every generated artifact | Every workflow run | None; reports only | GitHub report retention 14 days |

The initial production figures are operationally proportionate to the current
single-VM system. They are not achieved until a production-like report records
backup and restore elapsed time inside the targets. Logical daily dumps alone
cannot provide a 15-minute future RPO; that requires externally provisioned
continuous WAL/PITR capability.

## Pinned tools and deterministic formats

`scripts/recovery-tools.lock` is the source of truth for Linux amd64 tools:
age 1.3.1, jq 1.8.2, AzCopy 10.31.0, and ShellCheck 0.11.0, each with an
immutable release URL, archive SHA-256, and expected installed executable
SHA-256. `scripts/install-recovery-tools.sh` rejects either mismatch. Runtime
operations re-hash resolved executables and record applicable hashes.
PostgreSQL tools
come from the digest-pinned TimescaleDB image. GitHub Actions and container
images are SHA/digest pinned and checked by `scripts/verify-action-pins.sh`.
The host OS, Docker, Bash, core utilities, Java and OpenSSL remain part of the
externally patched and attested VM/runner baseline; their runtime versions must
be captured with drill evidence.

The only canonical JSON implementation is `jq 1.8.2 --compact-output
--sort-keys`, identified as `jq-1.8.2-cS-v1`. Checksums are lowercase SHA-256
(`sha256-lowercase-v1`). Archives use age format v1 with one native X25519
recipient (`age-x25519-v1`). Manifests use raw Ed25519 signatures through
OpenSSL 3 `pkeyutl` (`ed25519-openssl-pkeyutl-v1`). The manifest records the
age recipient key ID and Ed25519 public-key ID as SHA-256 values.

The age decryption identity/private key must never exist on the ordinary backup
VM. Keep it in a separately controlled recovery environment, offline escrow,
or approved HSM/secret mechanism and test access. The current design permits a
source-host Ed25519 signing private key so the producer can sign. This detects
storage substitution and accidental corruption, but it does not protect
against full producer-host compromise: an attacker controlling the producer
and signing key can create and sign a malicious backup. Use hardware-backed or
remote signing in a future hardening item if that threat must be reduced.

## Backup set and manifest

Each generation is named
`duit-pg-YYYYMMDDTHHMMSSZ-<16-lowercase-hex>` and contains exactly:

- `<id>.dump.age`: encrypted `pg_dump --format=custom` archive;
- `<id>.manifest.json`: canonical signed manifest;
- `<id>.manifest.ed25519`: 64-byte Ed25519 signature;
- `<id>.verification.json`: pre-upload verification report;
- `<id>.complete.json`: untrusted completion index.

Files and directories are owner-only (`0700`/`0600`). Generation files are
written under an exact `.partial-<id>` directory and atomically renamed only
after dump list inspection, encryption, manifest signing, and verification.
Failures clean only that validated partial generation.

Plaintext is written only to owner-only `BACKUP_STAGING_ROOT`, preferably
`/run/duit-backup/plaintext-staging` on tmpfs, with an exact Duit name. After
obtaining the global lock, the next operation normalizes the root and removes
only exact regular files owned by its runtime UID. Symlinks, path escapes,
unexpected names/types and ownership mismatches fail closed. No configured root
is recursively emptied.

The bounded lock is a kernel `flock` held by a dedicated keeper process. The
keeper observes its parent and releases automatically after SIGKILL, OOM,
service death, power loss or reboot. The persistent lock file carries no busy
state; live contention still returns fixed exit 11.

The manifest records schema version, UTC time, PostgreSQL server and pg_dump
versions, application version/commit, source environment identifier, cluster
system identifier, database size, exact extension versions (`pgcrypto`,
`timescaledb`, `vector`), Flyway versions/checksums V1–V11, archive format,
size/checksums, algorithms/key IDs, capacity model, included categories, and
explicit exclusions. It never contains database passwords, database URIs,
JWT/Redis/OAuth/Azure credentials, logs, exports, or record values.

The completion marker is uploaded last and is deliberately untrusted. It names
the backup ID and exact object paths and SHA-256 values for the signed manifest,
signature, encrypted archive, and verification report. Verification and restore
independently enforce each hash, canonical JSON, algorithms, key IDs, Ed25519
signature, X25519 header, extension inventory, and Flyway chain. Marker presence
alone never makes a backup valid.

## Capacity formulas

All formulas are integer byte upper bounds and are evaluated before the
corresponding write:

- `dump_bound = ceil(pg_database_size * BACKUP_DUMP_BOUND_PERCENT / 100)`
  (default 120%).
- `age_bound = dump_bound + ceil(dump_bound / 65536) * 32 + 1 MiB`.
- `backup_staging_free_required = dump_bound + backup_reserve`.
- `backup_root_free_required = age_bound + backup_reserve` (default reserve
  5 GiB). Plaintext and encrypted data are kept in separate configured roots.
- `upload_readback_free_required = largest_uploaded_object + readback_reserve`
  (default reserve 1 GiB). Read-back is sequential and each verified object is
  removed before the next.
- `decrypt_bound = ceil(manifest_plaintext_size * 110 / 100)`.
- `restore_expansion_bound = max(ceil(source_database_size * 150 / 100),
  ceil(manifest_plaintext_size * 500 / 100))`.
- `restore_host_free_required = decrypt_bound + restore_reserve`.
- `restore_cluster_free_required = restore_expansion_bound + restore_reserve`.

Backup, upload/read-back, decryption, and target expansion are separate failure
domains. A capacity failure exits before that stage writes and uses fixed exit
code 13/category `capacity`.

## Backup, off-site upload, and retention flow

1. Install pinned tools with `scripts/install-recovery-tools.sh` and prepend its
   `bin` directory to `PATH`.
2. Configure `/etc/duit/backup.env` from `.env.production.example`; never add
   the age identity/private key.
3. `scripts/backup-postgres.sh` acquires the bounded generation-wide lock,
   verifies V1–V11 and all extensions, preflights space, and captures the full
   Flyway/checksum, extension, server and cluster metadata in one statement
   immediately before and after `pg_dump`. Any drift rejects the generation.
   It then validates `pg_restore --list`, encrypts, signs and publishes.
4. `scripts/upload-postgres-backup.sh --latest` authenticates only through
   AzCopy managed identity, uploads the four authoritative objects, downloads
   and hashes each, then uploads and reads back the marker last. Retry count is
   bounded. Matching objects are reused, conflicts fail without mutation, and
   ambiguous client failures are resolved by read-back. No remote object is
   deleted; failed runs may leave only matching markerless objects for retry.
5. `scripts/prune-backups.sh` takes the same lock, independently verifies every
   candidate, preserves the newest minimum and daily/weekly/monthly sets, never
   follows a symlink, never touches `.partial-*`, and deletes only five exact
   regular files under the backup root.

TLS provides encryption in transit to Azure Blob. age provides client-side
encryption at rest independent of storage. Azure server-side encryption,
private endpoints/firewall, least-privilege `Storage Blob Data Contributor`
for the VM identity, reader-only recovery identity, soft delete/versioning,
immutability/deletion protection, lifecycle retention, capacity budget and
cost alerts must be provisioned and approved outside this PR. The container URL
must contain no SAS/query string. Storage-account keys, SAS values, connection
strings and encryption keys are forbidden.

## Restore state machine and safety controls

`scripts/restore-postgres.sh` uses fixed machine-readable stages and exit
codes: usage 2, configuration 10, busy 11, safety 12, capacity 13, integrity
20, authenticity 21, compatibility 22, infrastructure 30, backup 40, upload
41, restore 42, validation 43, and privacy blocked 50. Public categories never
contain raw exception text, record identifiers, addresses, or credentials.

The state machine is:

1. Acquire the same bounded recovery lock.
2. Independently validate all marker entries, hashes, canonical JSON, signature,
   algorithms, X25519 header, V1–V11 history, and required extension versions.
3. Validate the running target container ID, Unix socket, port, PostgreSQL
   system identifier (cluster fingerprint), server major, environment class,
   exact database name, available exact extensions, and destructive phrase.
   DNS/database name alone is never sufficient.
4. Prove the database does not exist and create it in this operation, recording
   an operation-specific database comment; or require the stronger exact-empty
   confirmation and prove an existing target has zero user objects.
5. Preflight private staging and target database capacity.
6. Reclaim only exact abandoned owner-matched plaintext after locking, decrypt
   in `RESTORE_STAGING_ROOT` (preferably tmpfs), verify its SHA-256, and inspect
   `pg_restore --list` again.
7. Create exact extensions, enter `timescaledb_pre_restore()`, restore with
   `--exit-on-error --no-owner --no-privileges`, and complete
   `timescaledb_post_restore()`.
8. Compare target-container Flyway versions/checksums with the signed manifest.
   Pass the exact database, cluster identifier, server major and history to the
   JDBC validator, which independently re-queries them before
   `Flyway.validateWithResult()`.
9. Validate constraints, the transactions hypertable and optional assertions.
   Production/staging then write `database_recovery_passed` with privacy
   blocked/exposure false and exit 50 before any smoke command.
10. Only CI/development may run the version-controlled smoke command. CI uses
    `SPRING_FLYWAY_ENABLED=false` after validation.
11. Write the canonical report and remove the exact owner-matched plaintext.

An archive/missing object/checksum failure is `integrity`; a signature/key
failure is `authenticity`; unsupported PostgreSQL/extension/Flyway state is
`compatibility`; storage/network/container/disk failures are classified
separately. A target created by the failed operation is force-dropped. An
operator-supplied explicit-empty target is quarantined rather than implicitly
destroyed. No restored personal record is printed.

## Privacy reconciliation gate

The current architecture has no durable deletion reconciliation source outside
the primary PostgreSQL/VM failure domain. Redis deletion markers expire and are
not a disaster-safe ledger. Therefore an older database backup can resurrect an
account deleted after the snapshot. Database recovery may pass, but production
or staging privacy reconciliation remains `blocked`, the restore exits 50, and
`production_service_exposure` remains `false`.

No external ledger is implemented here. A future separately reviewed design
would need an append-only off-site store in a different failure domain; an
HMAC-derived deletion identifier using a dedicated recoverable key; signed or
checksummed idempotent records; restricted access/retention; unique operation
IDs for duplicate handling; account deletion waiting for durable ledger write;
failure-closed deletion when persistence fails; a reconciliation transaction
that maps HMAC identifiers without logging raw IDs and deletes the restored
ownership graph; and a signed reconciliation report/checkpoint that proves all
records through a required high-water mark were applied. Until all of those
exist and are tested, there is no deletion-aware recovery claim. A local file
beside PostgreSQL is not an acceptable substitute.

Retained backups can contain data later deleted online. Account deletion does
not immediately rewrite historical backups. Retention shortening, access
restriction and legal review bound this residual risk; this document makes no
legal retention or compliance determination.

## Redis and session recovery

Do not restore Redis AOF/RDB after disaster recovery. Start an empty instance.
This intentionally removes refresh families, consumed-token sets, duplicate
retry values, CSRF values, rate-limit buckets, leases, JWT blocklists, Gmail
OAuth state and temporary privacy coordination state. All users must sign in
again; rate limits reset; in-flight work is abandoned and safely retried.

Rotate the JWT signing secret after a material recovery so outstanding access
tokens fail signature verification. Rotate refresh HMAC and retry-encryption
keys because old session state is discarded, and review Gmail token-encryption
key recovery separately because encrypted PostgreSQL Gmail credentials depend
on it. Communicate session invalidation to users and operators. Item 7's
residual risk remains: catastrophic Redis loss can remove deleted-user markers,
so an already-issued, otherwise-valid access JWT can work until its short
expiry. JWT rotation or waiting the maximum access-token lifetime plus clock
skew is mandatory before exposure.

## Application rollback

Prefer roll-forward. API, OCR and frontend releases are immutable images/build
artifacts and must record their commit/digest and configuration/secret version.
For Item 8, V1–V11 is unchanged, so rolling between the Item 7 API and Item 8 API
is schema-compatible. Never run reverse Flyway migrations.

Before rollback, prove the target image supports the installed schema and
current secret/config versions; generated API and frontend expectations remain
compatible; and OCR/API health checks pass. Refuse rollback if the old image
cannot understand the schema, depends on retired secrets/providers, would
start against an unvalidated restored database, or would expose an environment
whose privacy gate is blocked. Roll back frontend independently only to a known
compatible static build. Item 8 needs no frontend change.

## Automated drill and evidence

`.github/workflows/backup-restore-drill.yml` uses synthetic records only. It
installs hashed tools, validates scripts/systemd, builds the API, applies Flyway
V1–V11, seeds every requested table, backs up, verifies, destroys the source
database volume, starts fresh PostgreSQL and Redis, restores, runs Flyway
validate-only, checks 20 table counts plus representative money/shared/user
isolation assertions, starts the API with migration disabled, checks health and
authenticated-route rejection, and emits elapsed times. It uploads reports,
manifests and completion indexes only; no archive or private key.

Production completion evidence requires: the backup/verification/upload
reports; Azure object/read-back evidence; exact VM/tool/container versions; a
timed isolated restore report; Flyway/extension/integrity/smoke success; fresh
Redis and secret-rotation evidence; asset/provider reconciliation; the privacy
gate closed by an approved mechanism; operator approval; and monitoring green.

## Metrics and alerting

Scripts atomically merge Prometheus textfile metrics. Names include backup
success/failure timestamps, duration, size, verification status and age;
upload success/timestamp/duration; corruption detection; restore timestamp,
duration, fixed failure category and database status; restore-drill success,
duration and fixed failure reason; retention deletion count; privacy
reconciliation; and exposure status. Labels are fixed enums only. No metric or
log includes a user ID, email, transaction/receipt/Gmail content, credential,
database URI, or credential-bearing URL.

Alert when backup age exceeds 30 hours, the latest verification/upload fails,
corruption is detected, the weekly CI/monthly production drill is late, or
capacity is below formula. These alerts do not make the healthy live API
unready. A restored environment whose privacy reconciliation is blocked must
remain unexposed regardless of API health.

## systemd installation (manual)

`ops/systemd/duit-postgres-backup.service` and `.timer` are hardened templates
validated by CI where systemd is available. Installation is manual:

1. Create dedicated `duit-backup` identity and private backup/metric paths.
   Docker group access is root-equivalent; approve and audit this boundary.
2. Install the reviewed repository at `/opt/duit-api`, pinned tools, public age
   recipient, Ed25519 keys, and mode-0600 `/etc/duit/backup.env`. Do not install
   the age decryption identity.
3. Provision/test managed identity and Azure storage controls.
4. Copy units to `/etc/systemd/system`, run `systemd-analyze verify`, reload,
   start the service manually, inspect canonical reports, then enable the timer.
5. Route textfile metrics and alerts and perform the first isolated restore.

The service executes backup, upload/read-back, then pruning. All three use the
same bounded lock, so pruning cannot race an active generation. A stable `busy`
classification is preferable to waiting without bound.
