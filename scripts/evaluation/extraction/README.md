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

Run the local text acquisition baseline on those same files.

```sh
python3 scripts/evaluation/extraction/benchmark.py --raw-text-baseline /tmp/duit-fixtures
```

Tesseract 5.5.5 recovered all 13 receipt source lines, including the rotated
fixture, in 154.1 ms and 80.2 ms. Poppler 26.11.0 recovered all 8 PDF text
lines, in 21.4 ms and 14.0 ms. Python MIME decoding recovered all 9 source
lines in the three emails, taking 0.3–1.5 ms per fixture. These one-run
local timings cover text acquisition only. The metric is exact source line
recovery after whitespace normalization, with character sequence
similarity reported separately. The images use reproducible clean fonts
and do not represent field photographs.

Collect a JSON array with one row per case from an authorized real application
run. Each row needs the `id`, the sanitized `outcome` (success, timeout,
provider_error, invalid_response, or blocked), and the fields from the API
mapped to the names in cases.json. Report `latency_ms` and `total_tokens`
where available. Keep decimal amounts as strings and normalize each test
date to its intended local calendar date. Preserve failures and absent output
with their own row. Extra response data and unapproved inputs stay private.

Run `python3 scripts/evaluation/extraction/benchmark.py --results run.json
--provider 'Vertex model-revision environment'` for field and exact decimal
accuracy, separate quantity counts, invalid and missing field counts, per-task latency and recorded
token usage. Add the rate reference and billable input/output split to the
operator evidence before deriving cost estimates. Keep parsing accuracy and
transaction confirmation separate. The SGD statement is a parsing fixture. The frozen import path confirms MYR
debits. Historical FX candidate PR #90 qualifies foreign debits offline.

Qualification evidence here covers rendering, checksum, local text acquisition
and scoring checks. Authorize provider access separately for structured accuracy
and usage comparisons.
