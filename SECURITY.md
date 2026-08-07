# Security policy

## Supported code

Security fixes are applied to the current `main` branch. Historical FYP
snapshots and unmaintained feature branches are not supported releases.

## Reporting a vulnerability

Do not place credentials, personal financial data, exploit details, or an
unpatched proof of concept in a public issue.

This repository does not currently expose a confirmed private vulnerability
reporting endpoint, and no dedicated security email address has been published.
Contact the repository owner through their GitHub profile to establish a
private channel before sharing sensitive details. This limitation should be
revisited before a public production launch.

Include the affected commit/version, component or endpoint, reproduction
preconditions, impact, and a minimal safe proof. State whether credentials or
real user data may have been exposed. The maintainer will acknowledge the
report, assess severity, coordinate a fix, rotate affected secrets, and publish
an appropriate advisory after remediation.

Never include JWTs, refresh cookies, CSRF tokens, Redis session records, or
provider keys in a report. A suspected refresh replay or session-family
compromise should contain only timestamps, safe reproduction steps, and
correlated `X-Request-ID` values.

Never attach a personal-data export, password, receipt/statement image, Gmail
message body, payment QR payload, or provider response body to a public report.
Privacy-sensitive routes require the current password, narrow CSRF and exact
Origin/Referer validation, and fail-closed Redis abuse controls. See
[`docs/PRIVACY_AND_DATA_LIFECYCLE.md`](docs/PRIVACY_AND_DATA_LIFECYCLE.md) for
the verified deletion graph, session invalidation model, and residual backup,
provider, and catastrophic-Redis-loss limitations.

Backup archives, manifests, signatures, completion indexes, restore reports,
age identities and signing keys are security-sensitive. Never attach them to a
public report, even when the archive is encrypted. Report only the fixed
failure stage/category, affected application commit, backup ID when approved
for the private channel, and non-sensitive timing. Treat signing-key or backup
producer-host compromise as capable of forging new signed backups; storage
signatures do not protect against full producer compromise. The recovery trust,
key-custody and privacy-exposure boundaries are in
[`docs/BACKUP_AND_DISASTER_RECOVERY.md`](docs/BACKUP_AND_DISASTER_RECOVERY.md)
and [`docs/INCIDENT_RESPONSE.md`](docs/INCIDENT_RESPONSE.md).
