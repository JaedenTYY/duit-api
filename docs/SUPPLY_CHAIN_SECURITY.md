# Supply-chain security

## Threat model

Duit consumes code and build logic from Maven Central, the Gradle Plugin
Portal, PyPI, Docker Hub, and GitHub Actions. Relevant threats include a
compromised maintainer or release, dependency confusion or typosquatting,
mutable CI/action references, vulnerable transitive code, poisoned build
artifacts, leaked build credentials, and an unexpectedly vulnerable container
base. These controls reduce those risks; they do not prove that every upstream
component is benign.

## Supported toolchain

- Java 21 and Kotlin 1.9.25
- Gradle 8.14.3 through the checked-in wrapper
- Spring Boot 3.5.16
- Python 3.11 for the optional OCR service
- Trivy 0.70.0 in CI
- CycloneDX Gradle plugin 3.3.0 producing CycloneDX 1.6 JSON and XML

The Gradle distribution URL has the publisher's SHA-256 in
`gradle-wrapper.properties`. CI validates wrapper files before executing them.

## Resolution and integrity

`dependencyLocking { lockAllConfigurations() }` records resolved Maven versions
in `gradle.lockfile`. `gradle/verification-metadata.xml` records artifact
SHA-256 checksums. Gradle's default strict verification is used whenever that
metadata is present.

To review an update:

1. Change the smallest direct version or documented BOM override.
2. Run `./gradlew dependencies --write-locks`.
3. Run the full test matrix.
4. Only after inspecting the origin and expected diff, run
   `./gradlew --write-verification-metadata sha256 testClasses cyclonedxBom`.
5. Review every new checksum. Never accept unexpected repositories or broad
   verification changes merely to make a build pass.

Dynamic selectors are prohibited. Spring Boot's BOM remains authoritative
except for the security overrides documented next to the declarations.

## Vulnerability policy

- Applicable critical runtime findings block a change.
- Applicable high runtime findings block unless a specific exception names the
  advisory, exposure, compensating control, owner, review date, and expiry.
- Medium and low findings are triaged and normally repaired with the next safe
  patch.
- `ignore-unfixed` is not used. A scanner result is never globally suppressed.
- Development/test findings are assessed because build tools execute code in
  CI. They are not dismissed solely because they are outside the runtime JAR.

The sanitised baseline and dispositions are in
`docs/security/dependency-baseline/README.md`. There are currently no
unresolved dependency advisories and no exception file.

## CI controls

All action references use a full 40-character commit SHA with the reviewed
release in a comment. Workflow permissions default to `contents: read`; CodeQL
alone receives `security-events: write`. Pull-request workflows receive no
deployment credentials and no workflow deploys.

CI provides:

- wrapper validation, unit tests, Redis integration, and TimescaleDB/Flyway
  integration;
- runtime Gradle and OCR dependency scans;
- secret and infrastructure-configuration scanning;
- CodeQL Java/Kotlin analysis;
- production API and OCR image builds followed by final-image scans;
- bounded-retention SBOM, licence, test, and scanner artifacts.

The action-pin script is a second local/CI guard. Scan failures are enforced,
not `continue-on-error`.

## SBOM and licence review

Run:

```bash
./gradlew cyclonedxBom
./scripts/summarize-sbom-licenses.sh \
  build/reports/cyclonedx/bom.json \
  build/reports/security/runtime-licenses.csv
```

The release SBOM uses `runtimeClasspath`; the OCR dependency scan is separate
because it is a Python service. The CycloneDX plugin validates its documents,
and Trivy parsing provides an independent consumption check.

MIT, BSD, Apache-2.0, ISC, CC0, and similarly permissive licences are normally
allowed. EPL, MPL, LGPL, GPL with classpath exception, or other reciprocal
terms require distribution review. Unknown, custom, or conflicting metadata
requires manual source/repository inspection. Strong-copyleft code that would
impose incompatible distribution obligations is prohibited without explicit
legal review. Scanner uncertainty alone is not proof of incompatibility.

Current runtime metadata is complete. Logback's dual EPL/LGPL metadata is
accepted under its available EPL option; no dependency is approved under a
prohibited licence.

## Containers

The API builder and runtime and the OCR Python base use immutable multi-platform
digests with readable tag comments. The API and OCR processes run as dedicated
non-root users. The API Compose service drops Linux capabilities, sets
`no-new-privileges`, uses a read-only root filesystem, and supplies a bounded
`/tmp` tmpfs plus the explicit asset volume. Secrets and local outputs are
excluded by `.dockerignore`.

PostgreSQL and Redis are attached only to the private Compose network and are
not published to the host. Compose service image tags remain readable for
operations and are covered by weekly Docker Dependabot updates; image updates
must pass the same scan before release.

## Dependabot

Weekly Gradle, PyPI, GitHub Actions, and Docker update checks target `main`.
Compatible maintenance updates are grouped where review remains clear.
Security-sensitive and major changes require their own review and all CI gates.
There is no auto-merge.

## Incident response

For a suspected compromised dependency: stop releases, identify affected
commits and artifacts from locks/SBOMs, revoke exposed credentials, remove or
pin away from the component, rebuild from a clean runner, rescan, rotate keys
that may have entered the build, and publish a factual impact/remediation
record. Never reuse artifacts built before the trust decision.

## Release checklist

1. Clean checkout; wrapper validation and dependency verification succeed.
2. Locks and verification metadata match the reviewed dependency change.
3. Unit, Redis, PostgreSQL/Flyway, OCR, and HST regressions pass.
4. CycloneDX SBOM and licence report generate and parse.
5. Dependency, filesystem, CodeQL, and final-image scans pass.
6. Image ID/digest artifact is retained with the commit SHA.
7. No secret, `.env`, Git metadata, local report, or test fixture is in the
   image context.
8. Any exception is specific, owned, dated, and unexpired.

## Known limitations

- Advisory databases and package metadata can lag publication or contain
  errors.
- Checksums prove artifact identity, not that the publisher is trustworthy.
- Compose's third-party service tags are updated by automation rather than all
  being manually digest-pinned in this phase.
- CodeQL upload depends on GitHub code-scanning availability for the repository;
  the workflow result is the authority.
- This baseline does not provide build provenance signing or SLSA attestations.
