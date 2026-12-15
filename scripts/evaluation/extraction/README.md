# Synthetic extraction benchmark

The seven hand-authored cases contain no user or bank data. They cover a
multi-item MYR receipt, a rotated receipt, two synthetic statement layouts
with debit and credit, and three email layouts addressed to example.test.
They are smoke fixtures, with no representative bank or population sample.

Run `python3 scripts/evaluation/extraction/benchmark.py --render /tmp/duit-fixtures`
with Poppler installed. Preserve the output input hashes, manifest hash,
Poppler version and release SHA. The same source can produce different PNG
bytes across Poppler/font versions. The PDFs and EML files are deterministic
independent of that rasterizer.

Collect a JSON array with one row per case from an authorized real application
run. Each row needs the `id`, the sanitized `outcome` (success, timeout,
provider_error, invalid_response, or blocked), and the fields from the API
mapped to the names in cases.json. Report `latency_ms` and `total_tokens`
where available. Keep decimal amounts as strings and normalize each test
date to its intended local calendar date. Preserve failures and absent output
with their own row. Extra response data and unapproved inputs stay private.

Run `python3 scripts/evaluation/extraction/benchmark.py --results run.json
--provider 'Vertex model-revision environment'` for field and exact decimal
accuracy, invalid and missing field counts, per-task latency and recorded
token usage. Add the rate reference and billable input/output split to the
operator evidence before deriving cost estimates. Keep parsing accuracy and
transaction confirmation separate. The SGD statement is a parsing fixture
and the existing import path only confirms MYR debits.

Qualification evidence here is limited to rendering, checksum and scoring
self-checks. Authorize provider access separately. No provider invocation or
accuracy claim is part of fixture generation.
