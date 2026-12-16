"""Verify offline embedding decisions against a disposable pgvector database."""

import argparse
import json
import math
import subprocess
from pathlib import Path

from evaluate import ABSTAIN, ROOT, digest, read_table


def sql_text(value):
    return "'" + value.replace("'", "''") + "'"


def sql_vector(values):
    if len(values) != 384 or not all(math.isfinite(v) for v in values):
        raise ValueError("Expected 384 finite components")
    return sql_text(json.dumps(values, allow_nan=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("vectors", type=Path)
    parser.add_argument("results", type=Path)
    parser.add_argument("psql", nargs=argparse.REMAINDER, help="psql command for a disposable local database")
    args = parser.parse_args()
    if not args.psql:
        parser.error("supply a psql command for a disposable local database")
    export = json.loads(args.vectors.read_text())
    expected = json.loads(args.results.read_text())
    for name in ("catalogue.tsv", "queries.tsv"):
        fingerprint = digest(ROOT / name)
        assert export["fixtures_sha256"][name] == expected["fixtures_sha256"][name] == fingerprint
    assert export["models"] == expected["models"]
    assert export["vectors"]
    catalogue, queries = read_table("catalogue.tsv"), read_table("queries.tsv")
    catalogue_rows, query_rows = [], []
    for model, vectors in export["vectors"].items():
        for row in catalogue:
            fields = [sql_text(value) for value in (model, row["family"], row["label"])]
            catalogue_rows.append("(" + ",".join(fields + [sql_vector(vectors["catalogue"][row["family"]])]) + ")")
        for row in queries:
            fields = [sql_text(value) for value in
                      (model, row["split"], row["id"], row["family"], row["cohort"])]
            query_rows.append("(" + ",".join(fields + [sql_vector(vectors["queries"][row["text"]])]) + ")")
    sql = f"""
        BEGIN;
        SET LOCAL standard_conforming_strings = on;
        CREATE EXTENSION IF NOT EXISTS vector;
        CREATE TEMP TABLE eval_catalogue(model text, family text, label text, embedding vector(384));
        CREATE TEMP TABLE eval_queries(model text, split text, id text, family text, cohort text, embedding vector(384));
        INSERT INTO eval_catalogue VALUES {",".join(catalogue_rows)};
        INSERT INTO eval_queries VALUES {",".join(query_rows)};
        WITH ranked AS (
            SELECT q.split, q.model, q.id, c.label, 1 - (c.embedding <=> q.embedding) AS similarity,
                   dense_rank() OVER (PARTITION BY q.split, q.model, q.id ORDER BY c.embedding <=> q.embedding) AS rank
            FROM eval_queries q JOIN eval_catalogue c ON q.model = c.model
            WHERE NOT EXISTS (
                SELECT 1 FROM eval_queries hidden
                WHERE hidden.split = q.split AND hidden.family = c.family AND hidden.cohort = 'unseen'
            )
        )
        SELECT split, model, id, CASE WHEN max(similarity) >= 0.70 AND count(DISTINCT label) = 1
            THEN min(label) ELSE {sql_text(ABSTAIN)} END
        FROM ranked WHERE rank = 1 GROUP BY split, model, id ORDER BY split, model, id;
        ROLLBACK;
    """
    output = subprocess.run(
        [*args.psql, "-X", "-qAt", "-F", "\t", "-v", "ON_ERROR_STOP=1"],
        input=sql, text=True, check=True, stdout=subprocess.PIPE,
    ).stdout
    actual = {(s, m, i): label for s, m, i, label in (line.split("\t") for line in output.splitlines())}
    predictions = {
        (split, model, row["id"]): expected["results"][f"{split}/{model}"]["cases"][row["id"]]
        for model in export["vectors"]
        for row in queries
        for split in [row["split"]]
    }
    assert actual.keys() == predictions.keys(), "pgvector returned different query rows"
    mismatches = {key: (actual[key], label) for key, label in predictions.items() if actual[key] != label}
    assert not mismatches, mismatches
    print(f"pgvector parity passed for {len(actual)} decisions using {len(catalogue_rows)} catalogue vectors")


if __name__ == "__main__":
    main()
