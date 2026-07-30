# Backend dependency-security baseline

Baseline commit: `05896e97c82d2a1c866f7d6039441231733de273`

Scan date: 2026-07-29. Trivy 0.70.0 scanned a CycloneDX 1.6 SBOM generated
from the original Gradle graph and the separately deployed OCR
dependency graph. The remediated OCR graph is captured by the complete,
hash-verified `requirements.lock`. Reports in this directory are sanitised
summaries; raw scanner JSON remains build output and is not committed.

## Initial and final counts

| Scope | Critical | High | Medium | Low | Treatment |
| --- | ---: | ---: | ---: | ---: | --- |
| Initial Gradle + OCR | 3 | 48 | 45 | 13 | Upgraded supported dependency lines and added narrow security overrides |
| Final Gradle runtime + OCR | 0 | 0 | 0 | 0 | No unresolved advisory in the scanned dependency graphs |

The Gradle baseline included test components because the original project had
no runtime-only SBOM configuration. The final release SBOM deliberately covers
`runtimeClasspath`; test dependencies remain locked and verified and are
exercised by CI.

## High and critical disposition

- Spring Boot `3.2.4`/Spring Framework `6.1.5`/Spring Security `6.2.3` were
  upgraded together to Boot `3.5.16`, Framework `6.2.19`, and Security
  `6.5.11`. This resolves `CVE-2024-22262`, `CVE-2024-38816`,
  `CVE-2024-38819`, `CVE-2024-38821`, `CVE-2025-22228`,
  `CVE-2025-22235`, `CVE-2025-41249`, `CVE-2026-22732`, and
  `CVE-2026-22733`.
- Netty `4.1.107.Final` was moved to `4.1.136.Final`. This resolves
  `CVE-2025-24970`, `CVE-2025-55163`, `CVE-2026-33870`,
  `CVE-2026-33871`, `CVE-2026-42579`, `CVE-2026-42583`,
  `CVE-2026-42584`, `CVE-2026-42587`, `CVE-2026-44249`,
  `CVE-2026-45416`, `CVE-2026-45674`, `CVE-2026-47691`,
  `CVE-2026-50010`, `CVE-2026-55831`, `CVE-2026-55833`,
  `CVE-2026-56745`, and `CVE-2026-59901`.
- PostgreSQL JDBC moved from `42.6.2` to `42.7.12`, resolving
  `CVE-2026-42198` and the later `CVE-2026-54291`.
- Google Cloud Vision moved from `3.66.0` to `3.92.0`, bringing a current gRPC
  line and resolving `CVE-2025-55163` in the original gRPC graph.
- Jackson moved from `2.15.4` to the aligned `2.21.5` BOM, resolving
  `GHSA-r7wm-3cxj-wff9`, `CVE-2026-54512`, and `CVE-2026-54513`.
- Test libraries moved to current compatible lines; this resolves
  `CVE-2024-57699` in json-smart and `CVE-2026-24400` in AssertJ.
- OCR Pillow moved from `10.1.0` to `12.3.0`, resolving
  `CVE-2023-50447`, `CVE-2024-28219`, `CVE-2026-54058`,
  `CVE-2026-54059`, `CVE-2026-54060`, `CVE-2026-55379`,
  `CVE-2026-55380`, `CVE-2026-59197`, `CVE-2026-59199`,
  `CVE-2026-59200`, `CVE-2026-59204`, and `CVE-2026-59205`.
- OCR python-multipart moved from `0.0.6` to `0.0.32`, resolving
  `CVE-2024-24762`, `CVE-2024-53981`, `CVE-2026-24486`,
  `CVE-2026-42561`, `CVE-2026-53539`, and related lower-severity findings.

All initial medium and low findings were re-scanned after these upgrades. The
final result is zero at every severity, so there is no advisory suppression or
time-bounded exception in this baseline.

## Direct version changes

| Component | Before | After | Reason |
| --- | --- | --- | --- |
| Spring Boot | 3.2.4 | 3.5.16 | Supported Spring 3.x line and security fixes |
| Kotlin plugins | 1.9.23 | 1.9.25 | Spring 3.5-compatible maintenance line |
| Gradle | 8.7 | 8.14.3 | Supported Java 21 wrapper with pinned distribution checksum |
| Google Cloud Vision | 3.66.0 | 3.92.0 | Maintained provider SDK and gRPC graph |
| PDFBox | 3.0.2 | 3.0.8 | Patch/security maintenance |
| JJWT | 0.12.5 | 0.13.0 | Aligned maintained modules |
| Springdoc | 2.5.0 | 2.8.16 | Spring Boot 3.5 compatibility |
| MockK | 1.13.10 | 1.14.11 | Maintained test tooling |
| OCR Python packages | 2023-era pins | Current Python 3.11-compatible pins | Remove one critical and sixteen high findings |

The Netty, PostgreSQL JDBC, Jackson, Commons Lang, and test-only Commons
Compress overrides are documented next to their declarations in
`build.gradle.kts`. They exist because the current Spring/Testcontainers BOMs
lag a published fix.
