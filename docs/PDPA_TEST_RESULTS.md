# PDPA test results

Run on 24 December 2026 on one Mac and on GitHub, with synthetic accounts and
simulated providers. No Gemini or Vision request was made. These results are separate from
the ones recorded for the 20 December release (Table 4.3 of the report), which
describe an older build.

## Automated tests

| Suite | Result |
|---|---|
| API unit tests | 508 of 508 passed |
| API tests on PostgreSQL (Testcontainers) | 98 of 98 passed |
| API tests on Redis (Testcontainers) | 26 of 26 passed |
| Web component and store tests | 374 of 374 passed, 60 files |
| Browser tests, Chromium | 69 of 69 passed |
| Browser tests, WebKit | 69 of 69 passed |
| Browser tests, Firefox | 69 of 69 passed, on GitHub only. Firefox does not start on this Mac |
| Type check and lint | No errors. Lint reports 1,531 style warnings, not reviewed here |
| API contract | The web copy matches the API |

Failures found and fixed on the way:

- Four browser checks still expected an old heading, or an amount written with
  four decimals. The checks were corrected.
- GitHub runs in UTC and showed a document's start date one day early. The app
  now always shows the Malaysian date.
- A session check edited earlier the same day was wrong. The original check was
  restored.
- The dependency scan reported CVE-2026-142242 in `jjwt`, which has no fixed
  version. Duit refuses encrypted tokens before the affected code runs, and a new
  test checks that. The scan skips this one warning until 31 January 2027.

## By requirement

[PDPA_REQUIREMENTS_TRACEABILITY.md](PDPA_REQUIREMENTS_TRACEABILITY.md) names the
tests for each requirement. PDPA-01 to PDPA-20 each have at least one automated
test, and all of them passed.

## Walk-through on the real API

A script used the web app against the real API, a new database and stand-in
providers that record what they receive. It ran at 390 px and 1280 px.

| Check | Result |
|---|---|
| Nothing is ticked on the sign-up form | Passed |
| Typed details survive reading both documents | Passed |
| Nothing is sent before the question, or after "Not now" | Passed |
| After "Allow", one photo and one text are sent | Passed |
| Card, phone and email are hidden in the text sent to the AI | Passed |
| After withdrawal the question returns and nothing is sent | Passed |
| Activity lists every confirmation, permission and withdrawal | Passed |
| Export downloads, and deletion signs the person out | Passed |

At 390 px only: a guest sees the notice before joining, an older account is asked
once and can still export or delete, and statements and Gmail ask first. All
passed.

## Not tested

- A live reading by Google Vision or Gemini after these changes, so the effect of
  masking on accuracy is unknown.
- A real Google sign-in for Gmail or Drive after these changes.
- Whether people understand the notices.
- The wording by a lawyer, or the Bahasa Malaysia by a fluent reader.
