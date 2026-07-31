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
