# Incident response and disaster recovery

## Control rules

Declare an incident, assign an incident commander and scribe, preserve logs and
object metadata without copying personal records into tickets, and freeze
deployments/deletions that could destroy evidence. Never restore over
production. Build a new isolated target, follow
`BACKUP_AND_DISASTER_RECOVERY.md`, and keep service exposure disabled until all
recovery evidence and the privacy gate pass. Prefer roll-forward. Never run a
reverse Flyway migration.

Use fixed public categories only: `configuration`, `busy`, `safety`,
`capacity`, `integrity`, `authenticity`, `compatibility`, `infrastructure`,
`backup`, `storage`, `restore`, `validation`, and `privacy`. Keep credentials,
database URLs, Blob URLs with credentials, IDs, emails, financial data, receipt
text and Gmail content out of incident channels.

The owner's page at `/admin` lists the errors of the last 30 days. Each failed request has
a reference, which is the `requestId` in the server log.

## Failure and threat matrix

| Scenario | Prevention | Detection | Recovery | Completion evidence | Residual risk |
|---|---|---|---|---|---|
| PostgreSQL volume loss | Off-site encrypted generations; least privilege | Database/container/volume health and backup-age alert | New cluster; verified restore | Target fingerprint, restore/Flyway/integrity/smoke reports | Data after RPO |
| PostgreSQL corruption | Checksums/storage monitoring; frequent dumps | Query/health errors and failed drills | Select last independently valid generation | Corruption classified separately from infra; clean drill | Latent corruption predating dump |
| Accidental table deletion | Restricted DB roles; change control | Audit/health/count anomalies | Isolated restore; validate; controlled cutover | V1–V11 and table assertions | Writes since snapshot |
| Environment destruction | Infrastructure inventory and off-site storage | VM/resource monitoring | Rebuild VM/config then restore | Image/config/key versions and full drill | Manual cloud rebuild delay |
| Redis loss | Treat Redis as non-authoritative | Redis alerts; session errors | Start empty, rotate/invalidate sessions | Redis DB size zero, rotations, communication | Unexpired JWT until rotation/expiry |
| Backup corruption | SHA-256, signature, read-back, restore drills | Integrity exit 20/corruption metric | Quarantine; use earlier verified copy | All independent hashes/signature/list/restore pass | Multiple copies may share latent fault |
| Backup theft | age X25519; storage RBAC/immutability | Azure access logs/alerts | Revoke storage access; rotate impacted keys; investigate | Access review and key-rotation record | Metadata/timing leakage; decryption-key compromise |
| Backup credential compromise | Managed identity; no SAS/key in repo | Entra/Blob logs | Disable identity, issue new RBAC, inspect objects | New identity tested, object inventory reconciled | Existing copied encrypted objects |
| Partial upload | Marker-last, overwrite false, read-before/write/read-after | Missing marker/read-back failure | Reuse matching objects; never delete conflicts | Four object hashes then marker hash independently pass | Markerless matching-object storage cost |
| Storage outage | Bounded retry; retain local verified minimum | Upload alert and backup-age metric | Preserve local copy, retry when storage returns | Successful later read-back | Same-VM local copy shares VM failure domain |
| Disk exhaustion | Explicit preflight formulas and alerts | Capacity exit 13 | Add approved capacity or prune only verified old generations | Preflight/report and newest copies preserved | Sudden growth beyond estimate |
| Interrupted backup | Crash-safe kernel lock; private staging; atomic generation | No generation marker; backup failure metric | Next lock owner removes only exact owner-matched plaintext; rerun | SIGKILL contract and new verified generation | Markerless encrypted temporary disk consumption |
| Interrupted restore | New/empty target and exit-on-error | Restore exit 42/report | Drop operation-created target; create a fresh target | New operation ID and complete report | Explicit-empty target requires manual quarantine |
| Restore to wrong environment | Container checks plus independent JDBC database/cluster/server binding | Safety/target-validation failure | Stop; resolve intended target out of band | Container and JDBC return the exact expected identity | Operator can still approve wrong fingerprint |
| Old app on new schema | Compatibility gate and immutable images | Startup/smoke failure | Prefer roll-forward; refuse incompatible rollback | Schema/image compatibility record | Undocumented behavioral incompatibility |
| New app on old schema | Restore before Flyway validate; migration-disabled smoke | Flyway validation failure | Select correct V1–V11 backup/image | Restored history/checksums pass before startup | Future migration policy needs reassessment |
| Deleted-account resurrection | Exposure hold and privacy blocker | Reconciliation status is blocked | Do not expose; future external deletion ledger required | Signed high-water reconciliation evidence (not currently possible) | Explicit current architectural blocker |
| Stale-session resurrection | Never restore Redis; rotate JWT/session keys | Fresh Redis check and auth failures | Force reauthentication | DB size zero, rotations and notification | Short JWT window if rotation delayed |
| Asset loss | V1–V11 stores no authoritative file asset; inventory reserved volume | Missing-reference/application checks | Restore DB metadata; reconcile external URL manually | Asset inventory and missing-asset report | External URL can remain unavailable |
| Provider outage | Mock/disabled modes and timeouts where implemented | Provider health/error metrics | Keep core recovery isolated; reconnect after service returns | Provider credential/config and targeted tests | Provider-retained state outside Duit control |
| Malicious backup substitution | Ed25519 signature, key ID and independent object hashes | Authenticity exit 21 | Quarantine set; investigate signer/storage; use known generation | Trusted public key and clean restore report | Producer-host signing-key compromise can forge |
| Insider backup access | Least privilege, encryption, access logs, separation of decryption key | Azure/host audit logs | Revoke access; rotate; incident investigation | Access review and custody evidence | Authorized decryptor can access personal data |

## Incident sequence

1. Contain writes and public traffic. Record current API/OCR/frontend image
   digests, deployment commit, configuration versions, PostgreSQL/Redis state,
   last verified backup/upload/drill timestamps, and Azure object metadata.
2. Classify whether the source failure is database, infrastructure, storage,
   integrity, authenticity, session, provider, or privacy related. Do not print
   underlying personal data to diagnose.
3. Select a generation only after independent local/off-site object checks.
   Marker presence is only an index hint.
4. Provision a new isolated cluster and record socket, port, system identifier,
   environment and exact target name. Do not target the active production DB.
5. Run the restore state machine. If it fails, preserve canonical reports and
   discard an operation-created partial database. Never weaken a failed check.
   A persistent lock file is normal: kernel ownership, not file presence,
   determines busy state. Never delete it to clear a dead operation.
6. Start fresh Redis, rotate JWT and refresh keys, and restore configuration and
   secrets from the approved external system. Validate Gmail encryption-key
   compatibility before enabling Gmail work.
7. Validate database, extensions, Flyway history/checksums and integrity first.
   Production/staging must record the privacy block and exit 50 before any API
   smoke or startup command. Validate images only in an isolated approved path.
8. Keep public exposure false. The current external deletion ledger does not
   exist, so an older production restore remains privacy-blocked. Escalate to
   the product owner/security/legal reviewers; do not override with a local
   ledger.
9. Communicate the outage, forced sign-in, known recovery point and provider
   limitations without claiming compliance or zero data loss.
10. After approved cutover, monitor integrity, error, session and provider
    signals; preserve evidence; rotate incident credentials; complete a
    blameless review and corrective actions.

## Scenario-specific commands

Use only the reviewed commands in `scripts/`; operators supply secret values
through protected environment files. `restore-postgres.sh` intentionally
requires the completion marker path, signing public key, separately held age
identity, target container/user/database/environment/socket/port/system
identifier, destructive phrase, JDBC validation endpoint and smoke command.
Its production result remains exit 50 after database recovery because privacy
reconciliation is blocked.

The systemd timer is not an incident restore mechanism. Stop/disable it during
storage or signing-key compromise, preserve the last verified local copies,
and re-enable only after identity/key/object reconciliation.
