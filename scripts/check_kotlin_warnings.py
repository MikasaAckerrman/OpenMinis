#!/usr/bin/env python3
"""[P-02] Kotlin compiler-warning ledger gate.

The project has 53 legacy Kotlin compiler warnings (52 main + 1 unit test +
0 androidTest) measured on 16.12.2026. Enabling `allWarningsAsErrors` globally
would require touching legacy UI/protected files in P-02, so this gate freezes
the old warnings in a ledger instead: any new warning message (or an extra
instance of an existing message in the same file) fails CI. Line/column shifts
are ignored so unrelated edits do not trip the ledger. Removing warnings is
welcome and makes the ledger shrink.

[P-03] Coverage includes all three Kotlin source sets: main, unit test and
androidTest (`:app:compileDebugAndroidTestKotlin`). Identical warnings emitted
by two variant compiles of the same source location are de-duplicated. The
gate is fail-closed: an empty log or a log without any Gradle `> Task` lines is
an error, never a silent `0/53 OK`.

Usage:
  python3 scripts/check_kotlin_warnings.py --log /tmp/jvm.log \
      --baseline config/lint/kotlin-warnings-baseline.json
  python3 scripts/check_kotlin_warnings.py --log /tmp/jvm.log \
      --write-baseline config/lint/kotlin-warnings-baseline.json
"""
import argparse
import json
import re
import sys
from collections import Counter
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
APP_MARKER = "src/android/app/"
WARNING_RE = re.compile(r"^w: (?:file://)?(.+?):(\d+):(\d+) (.*)$")
TASK_RE = re.compile(r"^> Task (:[A-Za-z0-9_:]+)(?:\s+(.*))?$")
SKIPPED_STATUS = {"UP-TO-DATE", "FROM-CACHE", "SKIPPED", "NO-SOURCE"}
REQUIRED_TASKS = (
    ":app:compileCloneKotlin",
    ":app:compileCloneUnitTestKotlin",
    ":app:compileDebugAndroidTestKotlin",
)


def normalize_path(raw: str) -> str:
    path = raw.replace("\\", "/")
    idx = path.find(APP_MARKER)
    return path[idx:] if idx != -1 else path


def parse_log(text: str) -> tuple:
    warnings = []
    seen_warnings = set()
    executed_tasks = set()
    gradle_tasks_seen = False
    for line in text.splitlines():
        task = TASK_RE.match(line.strip())
        if task:
            gradle_tasks_seen = True
            name, status = task.group(1), (task.group(2) or "").strip()
            if name in REQUIRED_TASKS and not (set(status.split()) & SKIPPED_STATUS):
                executed_tasks.add(name)
            continue
        m = WARNING_RE.match(line)
        if not m:
            continue
        raw_path, line_no, col_no, message = m.groups()
        rel = normalize_path(raw_path)
        if not rel.startswith("src/android/app/src/"):
            continue
        key = (rel, int(line_no), int(col_no), message.strip())
        if key in seen_warnings:
            # clone/debug variant compiles report the same source location twice
            continue
        seen_warnings.add(key)
        warnings.append({
            "file": rel,
            "line": int(line_no),
            "col": int(col_no),
            "message": message.strip(),
        })
    return warnings, executed_tasks, gradle_tasks_seen


def aggregate(warnings: list) -> dict:
    counts = Counter((w["file"], w["message"]) for w in warnings)
    entries = [
        {"file": file, "message": message, "count": count}
        for (file, message), count in sorted(counts.items())
    ]
    return {
        "total": len(warnings),
        "entries": entries,
        "by_file": sum(1 for _ in {w["file"] for w in warnings}),
    }


def baseline_document(summary: dict) -> dict:
    return {
        "schema": 1,
        "created_at": "2026-12-16",
        "reason": (
            "Legacy Kotlin compiler warnings captured in P-02 before enabling the CI gate; "
            "P-03 extends coverage to all three source sets (main, unit test, androidTest; "
            "androidTest currently emits 0 warnings). Global allWarningsAsErrors is not "
            "enabled because the 53 existing warnings include UI/protected files. This "
            "ledger fails CI on any new warning; line/column shifts are ignored. Reduce "
            "entries as warnings are fixed; never add entries without review."
        ),
        "command": (
            "./gradlew :app:testCloneUnitTest :app:compileDebugAndroidTestKotlin "
            "--no-daemon -Dorg.gradle.jvmargs=\"-Xmx4g\" (clean/rerun so compile tasks execute)"
        ),
        "total": summary["total"],
        "files_with_warnings": summary["by_file"],
        "entries": summary["entries"],
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--log", required=True, type=Path,
                    help="Gradle log captured from a run that compiled all three required Kotlin tasks")
    ap.add_argument("--baseline", type=Path, default=None,
                    help="ledger JSON to compare against")
    ap.add_argument("--write-baseline", type=Path, default=None, metavar="PATH",
                    help="write current warnings as a baseline JSON file")
    ap.add_argument("--allow-skipped-compile", action="store_true",
                    help="do not fail if required compile tasks did not execute (log still needs > Task lines)")
    args = ap.parse_args()

    try:
        text = args.log.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        print(f"WARNING LEDGER ERROR: cannot read log {args.log}: {exc}", file=sys.stderr)
        return 1

    warnings, executed, tasks_seen = parse_log(text)
    if not tasks_seen:
        print(
            "WARNING LEDGER ERROR: log has no Gradle '> Task' lines "
            "(empty or truncated log); refusing to report 0 warnings",
            file=sys.stderr,
        )
        return 1
    missing = [t for t in REQUIRED_TASKS if t not in executed]
    if missing and not args.allow_skipped_compile:
        print(
            "WARNING LEDGER ERROR: required compile task(s) did not execute in log: "
            + ", ".join(missing)
            + " (run a clean build or --rerun-tasks so warnings are emitted)",
            file=sys.stderr,
        )
        return 1

    summary = aggregate(warnings)
    print(
        f"Kotlin compiler warnings: total={summary['total']} "
        f"files={summary['by_file']} tasks={sorted(executed)}"
    )

    if args.write_baseline is not None:
        doc = baseline_document(summary)
        args.write_baseline.parent.mkdir(parents=True, exist_ok=True)
        args.write_baseline.write_text(
            json.dumps(doc, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        print(f"wrote warning ledger: {args.write_baseline} ({summary['total']} warnings)")

    failed = False
    if args.baseline is not None:
        baseline_path = args.baseline
        if not baseline_path.is_absolute() and not baseline_path.exists():
            baseline_path = REPO_ROOT / baseline_path
        try:
            baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            print(f"WARNING LEDGER ERROR: cannot read baseline {args.baseline}: {exc}", file=sys.stderr)
            return 1
        allowed = {
            (e["file"], e["message"]): int(e.get("count", 1))
            for e in baseline.get("entries", [])
        }
        current = {(e["file"], e["message"]): int(e["count"]) for e in summary["entries"]}
        regressions = []
        for (file, message), count in sorted(current.items()):
            was = allowed.get((file, message), 0)
            if count > was:
                regressions.append((file, message, was, count))
        base_total = int(baseline.get("total", sum(allowed.values())))
        if regressions:
            failed = True
            print(
                f"WARNING LEDGER FAILED: {len(regressions)} new warning item(s); "
                f"current total {summary['total']} vs baseline {base_total}",
                file=sys.stderr,
            )
            for file, message, was, count in regressions:
                print(f"  +{count - was} {file}: {message} (baseline {was}, current {count})", file=sys.stderr)
        else:
            delta = base_total - summary["total"]
            suffix = f", reduced by {delta}" if delta > 0 else ""
            print(
                f"warning ledger OK: {summary['total']}/{base_total} warnings, "
                f"0 regressions{suffix} ({args.baseline})"
            )
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
