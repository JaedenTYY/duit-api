"""Render local synthetic inputs and score sanitized application output."""
import argparse
import hashlib
import json
import math
import subprocess
import time
from collections import Counter
from decimal import Decimal, InvalidOperation
from difflib import SequenceMatcher
from email import message_from_bytes
from email.message import EmailMessage
from email.policy import SMTP, default
from pathlib import Path

MANIFEST = Path(__file__).with_name("cases.json")
MONEY_FIELDS = {"total", "tax", "service", "subtotal"}
TASKS = ("receipt", "statement", "gmail")


def pdf(lines, rotated):
    def quote(value):
        return value.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")

    page_size = "340 420" if len(lines) > 4 else "500 300"
    drawing = "BT /F1 12 Tf 32 260 Td " + " 0 -20 Td ".join(f"({quote(line)}) Tj" for line in lines) + " ET"
    contents = drawing.encode("ascii")
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {page_size}] /Rotate {90 if rotated else 0}"
        " /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>".encode("ascii"),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Courier >>",
        b"<< /Length " + str(len(contents)).encode() + b" >>\nstream\n" + contents + b"\nendstream",
    ]
    result = bytearray(b"%PDF-1.4\n")
    offsets = [0]
    for i, obj in enumerate(objects, 1):
        offsets.append(len(result))
        result.extend(f"{i} 0 obj\n".encode() + obj + b"\nendobj\n")
    xref = len(result)
    result.extend(f"xref\n0 {len(offsets)}\n0000000000 65535 f \n".encode())
    result.extend(b"".join(f"{offset:010d} 00000 n \n".encode() for offset in offsets[1:]))
    result.extend(f"trailer\n<< /Size {len(offsets)} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode())
    return result


def fixtures(cases, output):
    output.mkdir(parents=True, exist_ok=True)
    artifacts = {}
    for case in cases:
        base = output / case["id"]
        path = base.with_suffix(".pdf")
        if case["task"] == "gmail":
            msg = EmailMessage(policy=SMTP)
            msg["From"] = "receipts@example.test"
            msg["To"] = "duit-evaluation@example.test"
            msg["Subject"] = f"Synthetic {case['layout']}"
            msg["Message-ID"] = f"<{case['id']}@example.test>"
            msg.set_content("\n".join(case["source"]))
            path = base.with_suffix(".eml")
            path.write_bytes(msg.as_bytes())
        else:
            path.write_bytes(pdf(case["source"], case["layout"] == "rotated"))
            if case["task"] == "receipt":
                subprocess.run(["pdftoppm", "-r", "150", "-png", "-singlefile", path, base], check=True)
                path = base.with_suffix(".png")
        artifacts[path.name] = hashlib.sha256(path.read_bytes()).hexdigest()
    return artifacts


def raw_text_baseline(cases, inputs):
    """Measure text acquisition independently of structured financial parsing."""
    result = {}
    for case in cases:
        base = inputs / case["id"]
        started = time.perf_counter()
        if case["task"] == "receipt":
            actual = subprocess.check_output(
                ["tesseract", str(base.with_suffix(".png")), "stdout", "-l", "eng", "--psm", "3"],
                text=True,
            )
        elif case["task"] == "statement":
            actual = subprocess.check_output(["pdftotext", "-layout", str(base.with_suffix(".pdf")), "-"], text=True)
        else:
            message = message_from_bytes(base.with_suffix(".eml").read_bytes(), policy=default)
            actual = message.get_content()
        elapsed_ms = (time.perf_counter() - started) * 1000
        expected_lines = [" ".join(line.split()) for line in case["source"]]
        actual_lines = [" ".join(line.split()) for line in actual.splitlines() if line.strip()]
        exact = sum((Counter(expected_lines) & Counter(actual_lines)).values())
        expected_text, actual_text = " ".join(expected_lines), " ".join(actual_lines)
        result[case["id"]] = {
            "exact_source_lines": exact,
            "source_lines": len(expected_lines),
            "text_similarity": SequenceMatcher(None, expected_text, actual_text, autojunk=False).ratio(),
            "latency_ms": elapsed_ms,
        }
    return result


def field_outcome(expected, actual, numeric):
    if actual is None:
        return "missing"
    if numeric:
        try:
            parsed = Decimal(actual) if isinstance(actual, str) else Decimal("NaN")
            if not parsed.is_finite() or parsed < 0:
                return "invalid"
            return "correct" if parsed == Decimal(expected) else "wrong"
        except InvalidOperation:
            return "invalid"
    if type(actual) is not type(expected):
        return "invalid"
    return "correct" if actual == expected else "wrong"


def score(cases, rows):
    expected_ids = {case["id"] for case in cases}
    found = {row["id"]: row for row in rows}
    if found.keys() != expected_ids or len(found) != len(rows):
        raise ValueError("Each case ID must appear exactly once; record provider failures explicitly.")
    result = {}
    for task in TASKS:
        cases_for_task = [case for case in cases if case["task"] == task]
        fields = Counter()
        money = Counter()
        quantities = Counter()
        outcomes = Counter()
        latency = []
        token_usage = 0
        measured_tokens = 0
        for case in cases_for_task:
            row = found[case["id"]]
            outcome = row["outcome"]
            if outcome not in {"success", "timeout", "provider_error", "invalid_response", "blocked"}:
                raise ValueError("Use a documented outcome")
            duration = row.get("latency_ms")
            if duration is not None:
                if not isinstance(duration, (int, float)) or not math.isfinite(duration) or duration < 0:
                    raise ValueError("Latency must be a finite nonnegative number")
                latency.append(duration)
            if (count := row.get("total_tokens")) is not None:
                if type(count) is not int or count < 0:
                    raise ValueError("Usage must be a nonnegative integer")
                token_usage += count
                measured_tokens += 1
            outcomes[outcome] += 1
            for name, expected in case["expected"].items():
                monetary = name in MONEY_FIELDS or name.endswith("_amount")
                quantity = name.endswith("_quantity")
                actual = row.get("fields", {}).get(name) if outcome == "success" else None
                status = field_outcome(expected, actual, monetary or quantity)
                fields[status] += 1
                if monetary:
                    money[status] += 1
                if quantity:
                    quantities[status] += 1
        latency.sort()
        result[task] = {
            "case_outcomes": dict(outcomes), "field_counts": dict(fields), "amount_counts": dict(money),
            "field_accuracy": fields["correct"] / fields.total(), "quantity_counts": dict(quantities),
            "exact_amount_accuracy": money["correct"] / money.total() if money.total() else None,
            "latency_samples": len(latency),
            "latency_p50_ms": latency[math.ceil(len(latency) * 0.5) - 1] if latency else None,
            "latency_p95_ms": latency[math.ceil(len(latency) * 0.95) - 1] if latency else None,
            "total_tokens": token_usage if measured_tokens else None, "token_usage_samples": measured_tokens,
        }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--render", type=Path)
    parser.add_argument("--raw-text-baseline", type=Path, help="Read rendered inputs using local Tesseract, Poppler and MIME")
    parser.add_argument("--results", type=Path, help="JSON array of sanitized application results")
    parser.add_argument("--provider", help="Actual provider and model identifier for a results run")
    args = parser.parse_args()
    assert field_outcome("3.45", "3.4500", True) == "correct"
    assert field_outcome("3.45", 3.45, True) == "invalid"
    assert field_outcome("3.45", None, True) == "missing"
    cases = json.loads(MANIFEST.read_text())
    manifest_hash = hashlib.sha256(MANIFEST.read_bytes()).hexdigest()
    if args.render:
        print(json.dumps({"manifest_sha256": manifest_hash, "inputs": fixtures(cases, args.render)}, indent=2))
    if args.raw_text_baseline:
        print(json.dumps({"manifest_sha256": manifest_hash, "raw_text": raw_text_baseline(cases, args.raw_text_baseline)},
                         indent=2))
    if args.results:
        if not args.provider:
            parser.error("--results requires --provider")
        rows = json.loads(args.results.read_text())
        print(json.dumps({"provider": args.provider, "manifest_sha256": manifest_hash,
                          "tasks": score(cases, rows)}, indent=2))


if __name__ == "__main__":
    main()
