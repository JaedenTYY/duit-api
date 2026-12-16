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

These are 14 synthetic holdout cases, including four expected abstentions.
The 1.0000 covered precision corresponds to only one covered query for exact
and three for lexical. All-rows accuracy counts correct abstention, while
covered precision excludes all abstentions. The evaluator also prints
cohort counts, per-case outputs and local latency.

For local embedding runs, pass one directory per model. Each directory
contains a model.onnx and tokenizer.json. Candidate revisions are
`sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2@e8f8c211226b894fcb81acc59f3b34ba3efd5f42`
and `intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3`.
Use CPU ONNX, attention-mask mean pooling, L2 normalization and 384
dimensions. E5 adds query/passage prefixes. Store each model's vectors and
tokenizer provenance separately. Validate checkpoint identity and a real
pgvector catalogue before considering activation.

```sh
python3 scripts/evaluation/merchant/evaluate.py --minilm /path/minilm --e5 /path/e5
```

Provider comparison and the corpus needed to qualify release are still open.
The fixture corpus can expose behavior and regressions, with insufficient
sample and provenance breadth for a representative accuracy claim. Managed
inference or token costs require separately approved runs. No paid inference,
staging data, catalogue write or runtime activation was used for the reported
baseline.
