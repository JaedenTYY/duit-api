"""Evaluate fixed, locally authored merchant fixtures. Inference is entirely local."""
import argparse
import csv
import hashlib
import json
import re
import time
from pathlib import Path

ABSTAIN = "ABSTAIN"
ROOT = Path(__file__).resolve().parent


def read_table(name):
    with (ROOT / name).open(encoding="utf-8", newline="") as data:
        return list(csv.DictReader(data, delimiter="\t"))


def canonical(text):
    return " ".join(text.casefold().split())


def tokens(text):
    return set(re.findall(r"[^\W_]+", canonical(text)))


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def metrics(labels, predictions):
    paired = list(zip(labels, predictions, strict=True))
    matches = sum(a == b for a, b in paired)
    covered = sum(b != ABSTAIN for b in predictions)
    correct_covered = sum(a == b and b != ABSTAIN for a, b in paired)
    f1_scores = []
    for label in sorted(set(labels)):
        tp = sum(a == b == label for a, b in paired)
        errors = sum((a == label) != (b == label) for a, b in paired)
        f1_scores.append(2 * tp / (2 * tp + errors))
    return {
        "count": len(paired),
        "accuracy": matches / len(paired),
        "macro_f1": sum(f1_scores) / len(f1_scores),
        "covered_precision": correct_covered / covered if covered else None,
        "coverage": covered / len(paired),
    }


def closest(catalogue, scores, threshold):
    best = max(scores)
    if best < threshold:
        return ABSTAIN
    labels = {row["label"] for row, score in zip(catalogue, scores, strict=True) if score == best}
    return labels.pop() if len(labels) == 1 else ABSTAIN


def evaluate(catalogue, queries, methods):
    results = {}
    for split in ("tuning", "holdout"):
        split_queries = [query for query in queries if query["split"] == split]
        active_catalogue = [
            row for row in catalogue
            if row["family"] not in {q["family"] for q in split_queries if q["cohort"] == "unseen"}
        ]
        for name, predict in methods.items():
            predictions = []
            latency = []
            for query in split_queries:
                start = time.perf_counter()
                predictions.append(predict(query["text"], active_catalogue))
                latency.append((time.perf_counter() - start) * 1000)
            latency.sort()
            results[f"{split}/{name}"] = {
                **metrics([q["label"] for q in split_queries], predictions),
                "p50_ms": latency[len(latency) // 2],
                "p95_ms": latency[(95 * len(latency) - 1) // 100],
                "cases": {q["id"]: p for q, p in zip(split_queries, predictions, strict=True)},
                "cohorts": {
                    cohort: metrics(
                        [q["label"] for q in split_queries if q["cohort"] == cohort],
                        [p for q, p in zip(split_queries, predictions, strict=True) if q["cohort"] == cohort],
                    )
                    for cohort in sorted({q["cohort"] for q in split_queries})
                },
            }
    return results


def exact(text, catalogue):
    return next((row["label"] for row in catalogue if canonical(row["text"]) == canonical(text)), ABSTAIN)


def lexical(text, catalogue):
    query = tokens(text)
    scores = [len(query & cand) / len(query | cand) for cand in (tokens(row["text"]) for row in catalogue)]
    return closest(catalogue, scores, threshold=0.5)


def local_onnx(model_dir, kind, catalogue):
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer

    model_path = model_dir / "model.onnx"
    tokenizer_path = model_dir / "tokenizer.json"
    tokenizer = Tokenizer.from_file(str(tokenizer_path))
    tokenizer.enable_truncation(max_length=128)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    session = ort.InferenceSession(str(model_path), sess_options=options, providers=["CPUExecutionProvider"])

    def encode(text, prefix):
        ids = tokenizer.encode(prefix + canonical(text))
        values = {"input_ids": ids.ids, "attention_mask": ids.attention_mask, "token_type_ids": ids.type_ids}
        inputs = {arg.name: np.array([values[arg.name]], dtype=np.int64) for arg in session.get_inputs()}
        hidden = session.run(["last_hidden_state"], inputs)[0][0]
        vector = np.average(hidden, axis=0, weights=ids.attention_mask)
        length = np.linalg.norm(vector)
        if vector.shape != (384,) or not np.isfinite(vector).all() or length <= 0:
            raise ValueError("Expected one finite, nonzero 384-dimensional vector")
        return vector / length

    vectors = {r["family"]: encode(r["text"], "passage: " if kind == "e5" else "") for r in catalogue}

    queries = {}

    def predict(text, rows):
        query = encode(text, "query: " if kind == "e5" else "")
        queries[text] = query.tolist()
        return closest(rows, [float(query @ vectors[row["family"]]) for row in rows], threshold=0.70)

    return predict, {"model_sha256": digest(model_path), "tokenizer_sha256": digest(tokenizer_path),
                     "runtime": ort.__version__, "provider": "CPUExecutionProvider", "threads": 2}, {
        "catalogue": {key: vector.tolist() for key, vector in vectors.items()}, "queries": queries,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minilm", type=Path, help="Local directory with model.onnx and tokenizer.json")
    parser.add_argument("--e5", type=Path, help="Local directory with model.onnx and tokenizer.json")
    parser.add_argument("--write-vectors", type=Path, help="Optional local vector export for a disposable catalogue")
    args = parser.parse_args()
    catalogue = read_table("catalogue.tsv")
    queries = read_table("queries.tsv")
    assert len({row["family"] for row in catalogue}) == len(catalogue)
    assert len({q["id"] for q in queries}) == len(queries)
    assert not ({q["family"] for q in queries if q["split"] == "tuning"} &
                {q["family"] for q in queries if q["split"] == "holdout"})
    assert exact(" KOPI  AWAN PAGI ", catalogue) == "Food & Dining"
    assert lexical("DUITNOW TRF", catalogue) == ABSTAIN
    methods = {"exact": exact, "token_jaccard": lexical}
    models = {}
    vectors = {}
    for kind in ("minilm", "e5"):
        path = getattr(args, kind)
        if path:
            methods[kind], models[kind], vectors[kind] = local_onnx(path, kind, catalogue)
    hashes = {name: digest(ROOT / name) for name in ("catalogue.tsv", "queries.tsv")}
    results = evaluate(catalogue, queries, methods)
    if args.write_vectors:
        if not vectors:
            parser.error("--write-vectors requires at least one local model")
        args.write_vectors.write_text(json.dumps({
            "fixtures_sha256": hashes, "models": models, "vectors": vectors,
        }) + "\n")
    print(json.dumps({"fixtures_sha256": hashes, "models": models, "results": results}, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
