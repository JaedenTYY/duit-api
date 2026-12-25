# Privacy data flow

Where personal data enters Duit, where it goes and what stops it.

![Data flow between people, Duit and outside services](pdpa/data-flow.png)

Solid arrows from the permission check carry data only while the named permission
is on. Dashed arrows do not depend on a permission.

## Flows to outside services

| Flow | What leaves Duit | Needs permission | Hidden first |
|---|---|---|---|
| Receipt to Google Cloud Vision | The whole photo | `receipt_scan` | Nothing. A photo cannot be redacted here |
| Receipt text to Gemini | Text read by Vision | `receipt_scan`, checked again | Recognised identifiers |
| Statement text to Gemini | Text taken from the PDF on Duit's server | `statement_import` | Recognised identifiers |
| Gmail to Duit | Emails from the last 30 days that look like receipts, read-only | `gmail_import` and a Google sign-in | Not applicable |
| Email text to Gemini | Sender, subject, date and text | `gmail_import`, checked for each email | Recognised identifiers in subject and text |
| Weekly totals to Gemini | Totals, categories, shops, largest payments, shared-bill totals | `weekly_insight` | Name, email and friends' names are never added |
| Files to Google Drive | Receipt photos or an expense Sheet, in the person's own Drive | `drive_storage` and a Google sign-in | Nothing |
| Account emails to Azure email | Email address and the link: confirm an address, reset a password, or a request was approved | No. The person signs up or asks for it | Nothing |
| Request to join, to the approver through Azure email | Name and email address | No. The person asks to join | Nothing |
| Font request to Google Fonts | IP address and browser details | No | Nothing |

Image processing and text processing are separate steps with separate
credentials. Hiding a number in the text does nothing for the photo that Vision
already received.

## Flows that stay inside Duit

- Unusual-spending checks run on Duit's server.
- Shop matching with embeddings is switched off, and no text is sent for it.
- Bill splitting and settlement use only the database.
- The owner's page at `/admin` shows account totals, request counts and errors.
  It names nobody except the people waiting to join.

## Guests

A guest gives a display name and picks items. The bill's owner sees both. In a
group, every member sees names, payments and balances. Other guests on a single
bill see how many people picked an item, not who. The link works for one bill or
group and normally stops after seven days. The bill stays in its owner's account.

## Storage and location

| Store | Holds | Location |
|---|---|---|
| PostgreSQL | Accounts, expenses, statement rows, bills, consent history | Azure East Asia (Hong Kong) |
| Redis | Login sessions, rate limits, short locks | Same server |
| Backups | Encrypted copies of the database | Azure Blob Storage |

Photos, PDFs, full OCR text and email bodies are processed in memory or a
temporary file and are not kept. Periods are in the
[retention matrix](PRIVACY_AND_DATA_LIFECYCLE.md#retention-matrix).

## What Google says it does

Read on 24 December 2026. These are Google's published statements, not something
this project can check.

- Vision online requests are processed in memory and are not used for training:
  <https://docs.cloud.google.com/vision/docs/data-usage>
- Vertex AI does not train on customer data without permission:
  <https://docs.cloud.google.com/vertex-ai/generative-ai/docs/data-governance>
- Gemini on Vertex AI can cache content for up to 24 hours and log flagged
  requests for up to 90 days:
  <https://docs.cloud.google.com/vertex-ai/generative-ai/docs/learn/abuse-monitoring>

Duit has not arranged zero data retention. These statements apply to Vertex AI.
An unpaid AI Studio key has different terms and must not be used with real data.
