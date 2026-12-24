# PDPA wording for the CP2 report

Academic text for Sections 3.9, 3.10 and Chapter 4. Copy only the text under
**Report text**. The notes after it are for whoever edits the report and must
stay out of it.

---

## Report text

### Section 3.9: add after Table 3.6

**Privacy controls**

The privacy work completed on 24 December 2026 was designed with reference to the
seven principles of the Personal Data Protection Act 2010 (Act 709). Three acts
that are often combined were kept apart. A user agrees to the Terms and
Conditions, acknowledges the Privacy Notice, and separately permits each optional
use of an external service. The first two are required to create an account. The
third is off by default and covers receipt scanning, statement import, Gmail,
weekly AI reviews and Google Drive.

Each published document has a version, an effective date and a SHA-256 digest of
its wording. The interface sends the versions it displayed, and the server
rejects registration if either is no longer current. Acceptance and consent
records are append-only, enforced by database triggers, and are removed only when
the account is deleted. Figure X.1 shows the added tables and Figure X.2 the
consent lifecycle.

Permission is checked on the server immediately before data leaves Duit, not only
in the interface. A direct API request, a retry or a scheduled job is therefore
subject to the same rule. Receipt processing is checked twice, because the image
goes to Google Cloud Vision and the extracted text goes to Gemini. Recognised
email addresses, identity card numbers, telephone numbers and long account
numbers are masked in extracted text before it reaches Gemini. Masking cannot
alter an image that Vision has already received. Figure X.3 traces these flows.

*Additional rows for Table 3.6*

| Risk | Control / evidence | Residual concern |
|---|---|---|
| Processing without permission | Server check before each provider call; withdrawal takes effect on the next call. | Data already sent cannot be recalled. |
| Unclear legal basis for overseas processing | Notice names Hong Kong hosting and Google's global service. | No transfer assessment or legal review. |

### Section 3.10: replace the second paragraph

Receipt images are sent to Google Vision, and text from receipts, emails and
statements is sent to Gemini. Before the first use of each feature, Duit now asks
in one short paragraph what will be sent, that Google's AI receives it, what it is
for and what remains available if the user declines. The Privacy Notice, linked
from the same message, names each service. Declining and allowing are presented
with equal prominence, and a permission can be withdrawn later from the same
settings page. Manual expense entry and bill splitting require no optional
permission.

Guests who join a shared bill have no account, so a short notice appears before
they enter. It explains which details are kept, who can see them and how to
request a correction. The Privacy Notice is available in English and Bahasa
Malaysia, as Section 7 of the Act requires both the national language and
English. The Bahasa Malaysia text was machine-drafted and has not been reviewed
by a fluent legal reader.

These controls do not establish legal compliance. The application of the Act to a
student project, the basis for transferring data outside Malaysia and the need
for a data protection officer were not determined. Duit relies on published
statements by Google about storage and model training, which could not be
verified independently.

### Chapter 4: add as Section 4.1.4

**4.1.4 Privacy controls**

Table X.1 reports tests run on 24 December 2026, after the evidence cut-off for
Table 4.3. The two sets of results describe different builds and should not be
added together. Provider responses were simulated and all accounts were
synthetic.

*Table X.1 Verification of the privacy controls, 24 December 2026*

| Behaviour | Outcome |
|---|---|
| Registration without either confirmation | Refused by the interface and the server. |
| Outdated document version | Refused; no account created. |
| Existing account | Asked once. No past acceptance was created. Export and deletion stayed available. |
| Optional processing without permission | Refused by the API for all five purposes. |
| Withdrawal during receipt or Gmail processing | The remaining text was not sent to the AI. |
| Scheduled jobs | Skipped users who had withdrawn. |
| Account deletion | Removed the acceptance and consent history. Other accounts were unaffected. |
| Guest access | Limited to the joined bill, with the notice shown first. |

All twenty privacy requirements had at least one passing automated test. The wider
regression run passed 507 backend unit tests, 98 PostgreSQL integration tests, 26
Redis tests, 374 frontend tests and 69 browser tests in both Chromium and WebKit.
Firefox could not be started on the test computer. A further run against the real
API and a new database confirmed that no simulated provider was contacted before
permission was given, or after it was withdrawn (Figure X.4).

The results show that the controls behave as designed. They do not measure whether
users understand the notices, and the effect of masking on live extraction
accuracy was not tested. All of these results come from local tests.

---

## Notes for the editor (not report text)

**Figures.** All use synthetic accounts and are in `docs/pdpa/`.

| Placeholder | File | Suggested caption |
|---|---|---|
| Figure X.1 | `erd-legal-and-consent.png` | Tables added for legal versions, acceptance and consent |
| Figure X.2 | `consent-lifecycle.png` | Consent lifecycle for one optional purpose |
| Figure X.3 | `data-flow.png` | Personal data flow and the server permission check |
| Figure X.4 | `06-permission-request.png`, `10-permission-withdrawn.png` side by side | Permission request and withdrawal |
| Appendix C, optional | `01`, `04`, `05`, `08`, `11`, `13`, `14`, `15` | Registration, both notices, Privacy & Data, activity, export, deletion, guest notice |

**Before pasting**

1. Replace every `X` with the report's own numbers and update the lists of
   figures and tables.
2. Section 3.10 says "Users should be told this before their first upload". That
   is now done, so the replacement paragraph must remove the sentence.
3. Leave Table 4.3 as it is. Its numbers belong to the 20 December release.
4. The last sentence of Section 4.1.4 says the tests were local. Keep it even
   after the staging release, because the tests were not repeated there.
5. Do not write "PDPA compliant", "certified" or "approved". Do not write that
   Google never stores data.

**References to add** (check against the report's citation style)

- Personal Data Protection Act 2010 (Act 709) (Malaysia).
  <https://www.pdp.gov.my/wp-content/uploads/2026/10/Akta-709-cetakan-semula-2026-BI.pdf>
- Personal Data Protection (Amendment) Act 2024 (Act A1727) (Malaysia).
  <https://www.pdp.gov.my/wp-content/uploads/2024/11/Act-A1727.pdf>
- Google Cloud. (n.d.). *Cloud Vision API data usage FAQ*.
  <https://docs.cloud.google.com/vision/docs/data-usage>
- Google Cloud. (n.d.). *Vertex AI and zero data retention*.
  <https://docs.cloud.google.com/vertex-ai/generative-ai/docs/data-governance>
