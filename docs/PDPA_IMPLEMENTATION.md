# PDPA controls in Duit

How Duit's code addresses the seven principles of Malaysia's Personal Data
Protection Act 2010 (Act 709), as amended by Act A1727.

This is an engineering record. It is not legal advice, a certificate or a
statement that Duit complies with the Act. Whether and how the Act applies to a
student project has not been decided by a lawyer.

Related documents: [requirements and tests](PDPA_REQUIREMENTS_TRACEABILITY.md),
[test results](PDPA_TEST_RESULTS.md), [data flow](PRIVACY_DATA_FLOW.md),
[document versioning](LEGAL_DOCUMENT_VERSIONING.md) and
[data lifecycle](PRIVACY_AND_DATA_LIFECYCLE.md).

## The seven principles

| Principle | What Duit does | Where |
|---|---|---|
| General (s6) | Each optional use of an outside service needs its own permission, off by default. Expenses, totals and bill splitting work without any of them. | `ConsentService`, `ConsentPurpose`, `PermissionPrompt.vue` |
| Notice and Choice (s7) | A versioned Privacy Notice in English and Bahasa Malaysia, public at `/privacy`, shown at sign-up and to guests before they join. A short notice before each optional use says what is sent, why, to whom and what happens after "Not now". | `LegalDocumentService`, `resources/legal/`, `LegalAgreement.vue`, `SplitInvite.vue` |
| Disclosure (s8) | The API refuses to call a provider for a purpose the person has not allowed. The notice names every recipient. | `ConsentService.require`, `consentPurposes.ts` |
| Security (s9) | Existing controls: hashed passwords, encrypted Google tokens, per-account queries, password check before export and deletion, rate limits. New: known identifiers are hidden from text before it reaches the AI. | `IdentifierRedaction`, [session security](SESSION_SECURITY.md) |
| Retention (s10) | Stated periods for each kind of data. Photos and PDFs are not stored. Deletion removes the account's rows, including its consent history. | [Retention matrix](PRIVACY_AND_DATA_LIFECYCLE.md#retention-matrix), `AccountDeletionService` |
| Data Integrity (s11) | The person checks extracted details before they are saved and can edit an expense later. | `ReceiptReviewStep.vue`, transaction editing |
| Access (s12) | Download My Data returns the account's records, now with the consent history. Other corrections go to the operator. | `PrivacyExportService`, `PrivacySettingsView.vue` |

The owner's page at `/admin` follows the same principles. It counts accounts and
reads `system_request_counts` and `system_errors`, and it never opens a table that
holds expenses, bills, receipts or statements. Those two tables have no column for a
person, an IP address or an amount. A request is stored as its pattern, such as
`/bills/{id}`, and an error as its class, code line and fixed wording, because an
error's own text can quote what someone typed. The names and addresses of people
waiting to join are the only personal data on the page. `SystemLog`, `SystemOverview`.

Two amendments that matter for a real launch are operator duties, not code:
appointing a data protection officer where the thresholds are met (s12A), and
telling the Commissioner about a breach within 72 hours (s12B). Neither has been
arranged. The data export is a file download, not the data portability transfer
described in s43A.

## Three separate records

Agreeing to a contract, having read a notice and allowing a use of data are
different acts, so they are stored separately.

| Act | Record | Required? |
|---|---|---|
| Agrees to the Terms and Conditions | `user_legal_acceptances`, `accepted` | Yes, for an account |
| Acknowledges the Privacy Notice | `user_legal_acceptances`, `acknowledged` | Yes, for an account |
| Allows one optional use | `user_consent_events`, `granted` or `withdrawn` | No |

## Database

Migration `V23__legal_documents_and_consent.sql` adds three tables. It changes no
existing table and creates no records for existing accounts.
`V25__privacy_notice_1_1.sql` publishes Privacy Notice 1.1, which adds who sees what
when a friend paid the bill. `V26__one_split_payer_qr.sql` publishes 1.2, which adds the
QR an owner can put on one bill for a friend without an account.
`V28__invite_only_sign_up.sql` publishes 1.3, which says who sees a request to join and
that addresses are confirmed.

![Entity relationship diagram of the new tables](pdpa/erd-legal-and-consent.png)

- `legal_documents` holds a SHA-256 of the wording. The API refuses to show a
  file that no longer matches.
- Triggers refuse updates to all three tables. Acceptance and consent rows can
  be deleted only when their account is deleted.
- Times come from the database, not from the browser.

## Consent lifecycle

![Consent lifecycle](pdpa/consent-lifecycle.png)

The check reads the database on every call. There is no cache, so a withdrawal
counts for the next call. A receipt scan checks twice: before the photo goes to
Vision and again before its text goes to Gemini. A Gmail sync checks before each
email is sent to the AI.

## Endpoints

| Endpoint | Purpose |
|---|---|
| `GET /legal/documents/{terms\|privacy}?language=en\|ms` | Public. Current wording, version and effective date |
| `GET /legal/status` | What the caller has confirmed |
| `POST /legal/acceptances` | Confirm the current versions (existing accounts) |
| `POST /auth/register` | Now also requires both current versions |
| `GET /privacy/consents` | The caller's five permissions |
| `PUT /privacy/consents/{purpose}` | Give or withdraw one |
| `GET /privacy/activity` | The caller's history, newest first |

Existing endpoints for export, deletion, Gmail and Drive disconnection were
reused.

| Error | Meaning |
|---|---|
| `409 ERR_LEGAL_VERSION_409` | The version shown is not the current one |
| `403 ERR_LEGAL_REQUIRED_403` | Current documents not confirmed yet |
| `403 ERR_CONSENT_REQUIRED_403` | Permission for this purpose is off |

## Where each permission is enforced

| Purpose | Checked before | Code |
|---|---|---|
| `receipt_scan` | Vision, then Gemini | `ReceiptService` |
| `statement_import` | Gemini | `StatementService` |
| `gmail_import` | Opening Google sign-in, finishing it, reading Gmail, and each email sent to Gemini | `GmailConnectionService`, `GmailSyncService`, `GmailSyncScheduler` |
| `weekly_insight` | Gemini, for manual and scheduled reviews | `WeeklyInsightGeneratorService`, `WeeklyInsightSchedule` |
| `drive_storage` | Google sign-in, and each file sent | `DriveExportService`, `DriveReceiptService` |

Vision and Vertex AI keep their separate credentials.

## Before and after

| Before | After |
|---|---|
| Sign-up collected a name, email and password with no notice | Two separate, unticked confirmations with the documents one tap away |
| No Terms or Privacy Notice | Terms 1.0 and Privacy Notice 1.3, in English and Bahasa Malaysia |
| Choosing a receipt or statement sent it to Google | Nothing is sent until the person allows that purpose, in the app and in the API |
| Scheduled Gmail sync and weekly reviews ran when switched on | They also skip anyone without permission |
| No record of choices | Append-only history the person can read and download |
| AI received extracted text as it was | Emails, MyKad, phone, card and long numbers are hidden first, where recognised |
| Guests joined without a notice | A short notice comes before the Continue button |

## Remaining limitations

Technical:

- The owner's page is protected by a password only. There is no second sign-in step.
- A receipt photo goes to Google Vision whole. Redaction cannot change it.
- Redaction uses patterns. It misses names, addresses and unusual formats. Its
  effect on live AI accuracy was not measured.
- Shop names in weekly reviews are sent as typed.
- The API stops optional processing for an account that has not confirmed the
  current documents. It does not block that account's own records, so the prompt
  to confirm is enforced by the web app only.
- Disconnecting Gmail or Drive inside Google's own settings does not record a
  withdrawal in Duit.
- Allowing AI reviews again resumes a weekly schedule that was left on.
- A guest's name can be corrected or removed only by the operator, by hand.
- Unused accounts are not deleted automatically.
- Backups can hold deleted data until they are replaced.
- The app loads its font from Google, which receives the visitor's IP address.
- Encryption of the database disk was not checked, so it is not claimed.

Legal, for a qualified person to decide:

- Whether the Act applies to this project, and who the data controller is.
- The basis for hosting in Hong Kong and using Google's global service (s129). A
  transfer assessment has not been done.
- Whether a data protection officer or an impact assessment is needed.
- The wording of both documents. The Bahasa Malaysia was drafted by machine and
  needs a fluent reviewer.
- The governing law clause and the rule for people under 18.

## Information the operator must supply

| Setting | Meaning |
|---|---|
| `LEGAL_OPERATOR_NAME` | The person or organisation responsible for this copy of Duit |
| `LEGAL_CONTACT_EMAIL` | Where people send questions, corrections and complaints |

Until both are set, the pages say that the details are not published yet. Do not
open Duit to the public in that state: s7 requires contact details in the notice.
