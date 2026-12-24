# Duit privacy

Duit minimises application identifiers in provider calls, keeps access tokens
in browser memory, encrypts Gmail refresh credentials at rest, and provides
password-confirmed personal-data export and account deletion. Sign-up records
agreement to the Terms and acknowledgement of the Privacy Notice, and each
optional use of an outside service needs its own permission, which the API
enforces. The wording users see is in
[`src/main/resources/legal/`](src/main/resources/legal/). The complete
technical inventory, export allowlist, deletion graph, provider boundaries,
retention matrix, operational steps, and limitations are in
[`docs/PRIVACY_AND_DATA_LIFECYCLE.md`](docs/PRIVACY_AND_DATA_LIFECYCLE.md).

This is a statement of implemented engineering behavior. It is not a claim of
GDPR or Malaysian PDPA compliance, legal certification, or regulatory
approval. Online deletion does not immediately rewrite backups or guarantee
deletion from an external provider.

An older database restore can reintroduce data deleted after its snapshot.
Duit currently has no durable deletion ledger outside the primary database/VM
failure domain, so database recovery can succeed while privacy reconciliation
and production exposure remain blocked. The exact boundary is documented in
[`docs/BACKUP_AND_DISASTER_RECOVERY.md`](docs/BACKUP_AND_DISASTER_RECOVERY.md).

Bill expiry disables guest access according to the bill-access rules; privacy
maintenance does not physically delete the owner's bill history. Bills remain
until an explicit supported bill deletion or account deletion.

Security issues should follow [`SECURITY.md`](SECURITY.md). Do not submit
passwords, tokens, financial documents, exported ZIP files, or OAuth
credentials in an issue or report.
