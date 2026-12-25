# Legal document versioning

How the Terms and Conditions and the Privacy Notice are published, changed and
accepted.

## Where things live

| What | Where |
|---|---|
| Wording | `src/main/resources/legal/<type>-<version>.<language>.md` (`terms` or `privacy`; `en` or `ms`) |
| Published versions | `legal_documents`: type, version, language, SHA-256 of the wording, effective time |
| Who confirmed what | `user_legal_acceptances`: `accepted` for the Terms, `acknowledged` for the Privacy Notice |
| Optional permissions | `user_consent_events`, with the Privacy Notice version in force at the time |

The current version is the newest row whose `effective_at` has passed. The
client sends the version it showed; the server compares it with the current one
and sets the time itself.

## Why a published version cannot change

- A database trigger refuses `UPDATE` and `DELETE` on `legal_documents`.
- The API compares the file with the stored hash each time it serves one. An
  edited file is refused with an error instead of being shown.
- `LegalDocumentTextTest` fails the build when a file and its migration differ.

## Publishing a new version

1. Copy the four files that change to the new version number, for example
   `privacy-1.3.en.md` and `privacy-1.3.ms.md`. Both languages move together.
2. Have the wording reviewed, including the Bahasa Malaysia.
3. Add a new Flyway migration that inserts one row per file:

   ```sql
   INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) VALUES
       ('privacy', '1.3', 'en', '<shasum -a 256 of the file>', '2027-03-01T00:00:00+08'),
       ('privacy', '1.3', 'ms', '<shasum -a 256 of the file>', '2027-03-01T00:00:00+08');
   ```

4. Update the version in `LegalDocumentTextTest`.
5. In the web app, add one plain line about the change to `PRIVACY_CHANGES` in `src/views/LegalUpdateView.vue`.
6. Release the API. From the effective time, each signed-in person is asked once
   to read and confirm the version that changed. Earlier confirmations stay.

Never edit an applied migration or a published file, including to fix a typo.

## When a new version is needed

- A provider, a provider's region or what is sent to it changes.
- A new kind of personal data, a new purpose or a new recipient is added.
- A retention period changes.
- The person responsible for Duit changes. The operator name and contact come
  from `LEGAL_OPERATOR_NAME` and `LEGAL_CONTACT_EMAIL`, outside the hashed text,
  so filling them in for the first time does not need a new version.

A new optional purpose also needs its own value in `ConsentPurpose` and in the
check constraint on `user_consent_events`. Existing permissions never cover it.

## People who have not confirmed the current version

They are asked before they continue in the web app. They can still open Privacy
& Data, read both documents, download their data, disconnect services, delete
their account and sign out. The API refuses new optional permissions until they
confirm (`403 ERR_LEGAL_REQUIRED_403`). It does not block their existing
records, so nobody is locked out of their own data.

## How long the history is kept

Acceptances and permission events are kept for as long as the account exists and
are removed with it. Keeping them lets Duit show what was agreed and when; the
burden of proving consent is on the data controller (regulation 3, Personal Data
Protection Regulations 2013). Keeping proof after an account is deleted would
need a separate decision by the operator.
