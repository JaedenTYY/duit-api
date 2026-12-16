# SEA merchant fixture evaluation

This version contains 25 locally authored synthetic merchant families and 31
labelled descriptions. Merchant names are fictional research inputs. TNG
eWallet, DuitNow and GrabPay are descriptive gateway prefixes. The inputs
contain no bank data, customer transactions, mailbox records or user
preferences. A gateway-only, top-up, and unresolved payment description can
have the expected decision `ABSTAIN`.

The split is declared row by row and held-out families do not occur in the
tuning queries. Alias families retain their canonical entry. Unseen families
are excluded from that split's candidate catalogue. Confidence cutoffs are
fixed before results, at 0.50 lexical overlap and 0.70 cosine.

```sh
python3 scripts/evaluation/merchant/evaluate.py
```

| Held-out method | Accuracy | Macro F1 | Covered precision | Coverage |
| --- | --- | --- | --- | --- |
| Exact match with abstention | 0.3571 | 0.1895 | 1.0000 | 0.0714 |
| Token Jaccard with abstention | 0.5000 | 0.4222 | 1.0000 | 0.2143 |
| MiniLM ARM64 int8 | 0.6429 | 0.6742 | 0.8571 | 0.5000 |
| Multilingual E5 small FP32 | 0.5000 | 0.5119 | 0.5000 | 1.0000 |

These are 14 synthetic holdout cases, including four expected abstentions.
The 1.0000 covered precision corresponds to only one covered query for exact
and three for lexical. All-rows accuracy counts correct abstention, while
covered precision excludes all abstentions. The evaluator also prints
cohort counts, per-case outputs and local latency.

For local embedding runs, pass one directory per model. Each directory
contains a model.onnx and tokenizer.json. Candidate revisions are
`sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2@e8f8c211226b894fcb81acc59f3b34ba3efd5f42`
and `intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3`.

The measured files were MiniLM `onnx/model_qint8_arm64.onnx` and E5
`onnx/model.onnx`. The evaluator prints the SHA-256 of each model and tokenizer.
Use Python with NumPy 2.4.6, ONNX Runtime 1.32.0 and tokenizers 0.23.3. It uses two
CPU threads, attention-mask mean pooling, L2 normalization and 384 dimensions.
E5 adds query/passage prefixes. Each model has its own vector space.

```sh
python3 scripts/evaluation/merchant/evaluate.py --minilm /path/minilm --e5 /path/e5 \
  --write-vectors /tmp/duit-merchant-vectors.json > /tmp/duit-merchant-results.json
# The database must be disposable and local.
python3 scripts/evaluation/merchant/verify_pgvector.py \
  /tmp/duit-merchant-vectors.json /tmp/duit-merchant-results.json \
  docker exec -i disposable-timescale psql -U postgres -d postgres
```

On a local ARM64 Mac, one measured holdout run recorded warm p50/p95 of
1.44/2.80 ms for MiniLM and 3.14/5.00 ms for E5. These calls include query
encoding and in-memory search. The pgvector replay used 50 catalogue
vectors and reproduced all 62 predictions across the two splits in a
transaction that rolled back. The application integration test separately
uses real PostgreSQL to verify storing a 384-dimensional vector for a new
merchant and returning it from the similarity repository. It uses a fixed
synthetic vector source so the persistence check is repeatable.

MiniLM classified five of five known aliases and one of five unseen
families correctly, and abstained on three of four ambiguous descriptions.
E5 classified five of five known aliases and two of five unseen families
correctly, but assigned a category to every ambiguous description.
No paid inference or runtime activation took place. Model work had no
per-call service charge. Hosting cost and representative performance
remain unmeasured. The fixture corpus is too small and homogeneous to
qualify a release or establish the CP1 accuracy target.
