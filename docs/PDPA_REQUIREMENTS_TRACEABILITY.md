# PDPA requirements traceability

Each requirement, the code that meets it and the tests that check it. Outcomes
are in [PDPA_TEST_RESULTS.md](PDPA_TEST_RESULTS.md).

Test locations:

- **DB**: `PrivacyControlsIntegrationTest` (real PostgreSQL, API repository)
- **Unit**: `ConsentEnforcementTest` unless named (API repository)
- **Web**: component and store tests (web repository)
- **Browser**: `tests/e2e/privacy-consent.spec.ts` unless named (web repository)

| ID | Requirement | Principle | Implemented by | Tests |
|---|---|---|---|---|
| PDPA-01 | Registration without Terms acceptance is refused | Notice and Choice | `RegisterRequest`, `LegalAgreement.vue` | DB, Web, Browser |
| PDPA-02 | Registration without Privacy Notice acknowledgement is refused | Notice and Choice | `RegisterRequest`, `LegalAgreement.vue` | DB, Web, Browser |
| PDPA-03 | A valid registration stores both exact versions | Notice and Choice | `AuthService`, `LegalDocumentService.confirm` | DB, Browser |
| PDPA-04 | An outdated version is refused and the new one is shown | Notice and Choice | `LegalVersionOutdatedException`, `LoginView.vue` | DB, Web |
| PDPA-05 | Existing accounts are asked once, with no invented history, and keep their rights | Notice and Choice, Access | `LegalUpdateView.vue`, router guard | DB, Web, Browser |
| PDPA-06 | Each optional permission can be declined | General | `PermissionPrompt.vue`, `stores/consent.ts` | DB, Web, Browser |
| PDPA-07 | Manual expense entry works without any permission | General | No check on that path | DB, Browser |
| PDPA-08 | Direct API calls cannot bypass permissions | Disclosure | `ConsentService.require` | DB, Unit |
| PDPA-09 | Withdrawal stops later AI processing, including work already started | Disclosure | `ReceiptService`, `GmailSyncService` | DB, Unit, Browser |
| PDPA-10 | Scheduled jobs honour withdrawal | Disclosure | `WeeklyInsightSchedule`, `GmailSyncScheduler` | Unit, `GmailSyncSchedulerTest` |
| PDPA-11 | Disconnecting Gmail stops acquisition and removes the token | Disclosure, Retention | `GmailConnectionService` | DB, Unit |
| PDPA-12 | One account's permission does nothing for another | Security | Queries keyed by the signed-in user | DB |
| PDPA-13 | History keeps grants and withdrawals | Notice and Choice | `user_consent_events` and its triggers | DB |
| PDPA-14 | Export holds only the owner's personal data | Access, Security | `PrivacyExportService` | DB, `PrivacyExportServiceTest` |
| PDPA-15 | Deletion follows the documented retention policy | Retention | `AccountDeletionService`, cascades | DB, `AccountDeletionDatabaseIntegrationTest` |
| PDPA-16 | Guests see the privacy notice before joining | Notice and Choice | `SplitInvite.vue` | Web, Browser |
| PDPA-17 | A guest reaches only their own bill | Security | `BillSplitService` | DB |
| PDPA-18 | Both documents open in both languages without an account | Notice and Choice | `/legal/documents`, `LegalView.vue` | DB, Browser, `LegalDocumentTextTest` |
| PDPA-19 | Typed details survive opening a document | Notice and Choice | `LegalSheet.vue` over the form | Web, Browser |
| PDPA-20 | Logs hold no credentials or personal details for sign-up and permission changes | Security | `RequestCorrelationWebFilter` | DB |

Also covered by automated tests:

- Identifiers are hidden from text, while dates, amounts and merchants stay
  (`IdentifierRedactionTest`).
- The published wording matches its recorded hash, and both languages have the
  same numbered sections (`LegalDocumentTextTest`).
- Every table that holds personal data is listed for deletion
  (`AccountDeletionDatabaseIntegrationTest`).

## Principle to evidence

| Principle | Requirements | Screenshots |
|---|---|---|
| General | 06, 07 | [Permission request](pdpa/06-permission-request.png), [declined](pdpa/07-permission-declined.png) |
| Notice and Choice | 01 to 05, 13, 16, 18, 19 | [Registration](pdpa/01-registration.png), [notice](pdpa/04-privacy-notice-english.png), [notis](pdpa/05-privacy-notice-bahasa-malaysia.png), [guest](pdpa/15-guest-notice.png) |
| Disclosure | 08 to 11 | [Permissions](pdpa/09-permissions.png), [withdrawn](pdpa/10-permission-withdrawn.png) |
| Security | 12, 14, 17, 20 | [Connected services](pdpa/12-connected-services.png) |
| Retention | 11, 15 | [Account deletion](pdpa/14-account-deletion.png) |
| Data Integrity | Existing review and edit screens, not re-tested under a PDPA number | None new |
| Access | 05, 14 | [Export](pdpa/13-data-export.png), [activity](pdpa/11-privacy-activity.png) |
