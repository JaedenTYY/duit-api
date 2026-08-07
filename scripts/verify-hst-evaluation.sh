#!/usr/bin/env bash
set -euo pipefail

report="${1:-build/reports/hst/evaluation.txt}"

test -f "$report"
grep -Fxq "  True positives: 13" "$report"
grep -Fxq "  False positives: 0" "$report"
grep -Fxq "  True negatives: 785" "$report"
grep -Fxq "  False negatives: 102" "$report"
grep -Fxq "  Precision: 1.0000" "$report"
grep -Fxq "  Recall: 0.1130" "$report"
grep -Fxq "  F1: 0.2031" "$report"
grep -Fxq "Approximate serialized HST state size: 5215 bytes" "$report"

echo "HST deterministic classification and state-size assertions passed."
