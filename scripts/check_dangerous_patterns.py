#!/usr/bin/env python3
"""[И5 self-check] Static sweep for bug-breeding Kotlin patterns.

Born from the real bugs of this project: the silent dead Telegram button
was a `runCatching { }.getOrDefault("")` swallowing an IOException, and
the zombie RUNNING rows were swallowed CancellationExceptions. This sweep
makes the whole class visible WITHOUT waiting for user reports.

Patterns (every hit needs eyes, some are fine):
  1. SWALLOW   — runCatching{...} / getOrNull()+elvis-noise: an exception
                 is converted into a default value.
  2. GETDEFAULT— `.getOrDefault(` fallback call.
  3. EMPTYCATCH— catch (...) {} with an empty body.
  4. BANGBANG  — !! non-null assertions (crash-on-null by design).
  5. CANCELCATCH— catch of CancellationException: must rethrow; swallowing
                 it breaks structured concurrency (zombie jobs/rows).

Usage:
  python3 scripts/check_dangerous_patterns.py
  python3 scripts/check_dangerous_patterns.py --baseline config/lint/dangerous-patterns-baseline.json
  python3 scripts/check_dangerous_patterns.py --write-baseline config/lint/dangerous-patterns-baseline.json
  python3 scripts/check_dangerous_patterns.py [--gate MAX_TOTAL]

Exit 0 in report mode; --baseline exits 1 on any per-file/pattern growth;
--gate exits 1 when total > MAX_TOTAL.
"""
import argparse
import json
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
ROOT = REPO_ROOT / "src" / "android" / "app" / "src" / "main"
DEFAULT_BASELINE = REPO_ROOT / "config" / "lint" / "dangerous-patterns-baseline.json"

PATTERNS = {
    "SWALLOW": re.compile(r"runCatching\s*\{"),
    "GETDEFAULT": re.compile(r"\.getOrDefault\("),
    "EMPTYCATCH": re.compile(r"catch\s*\([^)]*\)\s*\{\s*\}"),
    "BANGBANG": re.compile(r"!!(?!\')"),
    "CANCELCATCH": re.compile(r"catch\s*\(\s*\w*:\s*(?:kotlinx\.coroutines\.)?CancellationException"),
}


def scan(root: Path = ROOT) -> dict:
    hits = {k: [] for k in PATTERNS}
    files = 0
    for path in sorted(root.rglob("*.kt")):
        rel = str(path).replace(str(root), "")
        files += 1
        try:
            lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        for no, line in enumerate(lines, 1):
            for name, rx in PATTERNS.items():
                if rx.search(line):
                    hits[name].append(f"{rel}:{no}")
    return {"files_scanned": files, "hits": {k: v for k, v in hits.items()}}


def by_file_counts(hits: dict) -> dict:
    by_file = {}
    for pattern, entries in hits.items():
        for entry in entries:
            rel = entry.rsplit(":", 1)[0]
            row = by_file.setdefault(rel, {})
            row[pattern] = row.get(pattern, 0) + 1
    return {rel: dict(sorted(counts.items())) for rel, counts in sorted(by_file.items())}


def baseline_document(summary: dict, by_file: dict) -> dict:
    return {
        "schema": 1,
        "created_at": "2026-12-16",
        "reason": (
            "Legacy baseline captured in P-02 before enabling the CI gate. "
            "These hits are existing code debt, not an allow-list for new code. "
            "Growth is forbidden; removals are welcome and should lower this file. "
            "Do not add entries without recording why in review."
        ),
        "root": "src/android/app/src/main",
        "files_scanned": summary["files_scanned"],
        "totals": summary["totals"],
        "grand_total": summary["grand_total"],
        "by_file": by_file,
    }


def check_baseline(summary: dict, by_file: dict, baseline: dict) -> list:
    regressions = []
    base_by_file = baseline.get("by_file", {})
    for rel, counts in by_file.items():
        allowed_counts = base_by_file.get(rel, {})
        for pattern, count in counts.items():
            allowed = int(allowed_counts.get(pattern, 0))
            if count > allowed:
                regressions.append((rel, pattern, allowed, count))
    base_total = baseline.get("grand_total")
    if base_total is not None and summary["grand_total"] > int(base_total) and not regressions:
        regressions.append(("<total>", "TOTAL", int(base_total), summary["grand_total"]))
    return regressions


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--gate", type=int, default=None,
                    help="exit 1 when the total hit count exceeds this")
    ap.add_argument("--baseline", type=Path, default=None,
                    help=f"fail if any file/pattern exceeds this baseline (CI: {DEFAULT_BASELINE})")
    ap.add_argument("--write-baseline", type=Path, default=None, metavar="PATH",
                    help="write the current scan as a baseline JSON file")
    ap.add_argument("--json", action="store_true", help="machine-readable output")
    ap.add_argument("--root", type=Path, default=None,
                    help="Kotlin source root to scan (default: src/android/app/src/main; for tests/fixtures)")
    args = ap.parse_args()

    scan_root = args.root.resolve() if args.root is not None else ROOT
    report = scan(scan_root)
    totals = {k: len(v) for k, v in report["hits"].items()}
    summary = {
        "files_scanned": report["files_scanned"],
        "totals": totals,
        "grand_total": sum(totals.values()),
    }
    by_file = by_file_counts(report["hits"])

    if args.write_baseline is not None:
        doc = baseline_document(summary, by_file)
        args.write_baseline.parent.mkdir(parents=True, exist_ok=True)
        args.write_baseline.write_text(
            json.dumps(doc, ensure_ascii=False, indent=2, sort_keys=False) + "\n",
            encoding="utf-8",
        )
        print(f"wrote baseline: {args.write_baseline} "
              f"({summary['files_scanned']} files, {summary['grand_total']} hits)")

    if args.json:
        print(json.dumps({**summary, "hits": report["hits"]}, ensure_ascii=False, indent=1))
    else:
        print(f"scanned {report['files_scanned']} .kt files ({scan_root})")
        for k, v in totals.items():
            print(f"  {k:12} {v}")
        print(f"  {'TOTAL':12} {summary['grand_total']}")
        for k in ("CANCELCATCH", "EMPTYCATCH", "SWALLOW"):
            for h in report["hits"][k][:25]:
                print(f"    [{k}] {h}")

    failed = False
    if args.baseline is not None:
        baseline_path = args.baseline
        if not baseline_path.is_absolute() and not baseline_path.exists():
            baseline_path = REPO_ROOT / baseline_path
        try:
            baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            print(f"BASELINE ERROR: cannot read {args.baseline}: {exc}", file=sys.stderr)
            return 1
        regressions = check_baseline(summary, by_file, baseline)
        base_total = baseline.get("grand_total", "?")
        if regressions:
            failed = True
            print(
                f"BASELINE FAILED: {len(regressions)} file/pattern item(s) above "
                f"baseline total {base_total} (current {summary['grand_total']})",
                file=sys.stderr,
            )
            for rel, pattern, allowed, count in regressions:
                print(
                    f"  +{count - allowed} {pattern} {rel} "
                    f"(baseline {allowed}, current {count})",
                    file=sys.stderr,
                )
        else:
            delta = (int(base_total) - summary["grand_total"]) if isinstance(base_total, int) else None
            suffix = f", reduced by {delta}" if delta and delta > 0 else ""
            print(
                f"baseline OK: {summary['grand_total']}/{base_total} hits, "
                f"0 regressions{suffix} ({args.baseline})"
            )

    if args.gate is not None and summary["grand_total"] > args.gate:
        print(f"GATE FAILED: {summary['grand_total']} > {args.gate}", file=sys.stderr)
        failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
