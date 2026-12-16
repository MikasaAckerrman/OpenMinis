#!/usr/bin/env python3
"""[P-02] Markdown coverage report for CI lint gates.

Reads the committed baselines and source counts; prints what rules/gates are
covered and their legacy baseline sizes. Used by the CI `lint` job summary.
"""
import json
import re
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
CONFIG = REPO_ROOT / "config" / "lint"


def main() -> int:
    dangerous = json.loads((CONFIG / "dangerous-patterns-baseline.json").read_text(encoding="utf-8"))
    warnings = json.loads((CONFIG / "kotlin-warnings-baseline.json").read_text(encoding="utf-8"))
    detekt_xml = (CONFIG / "detekt-baseline.xml").read_text(encoding="utf-8")
    detekt_ids = re.findall(r"<ID>([^<]+)</ID>", detekt_xml)
    detekt_rules = sorted({i.split(":", 1)[0] for i in detekt_ids})
    rust_core = len(list((REPO_ROOT / "src/native/miniscore/src").rglob("*.rs")))
    rust_daemon = len(list((REPO_ROOT / "src/native/minisd/src").rglob("*.rs")))
    swift_files = len(list((REPO_ROOT / "src/ios").rglob("*.swift")))
    totals = dangerous["totals"]
    patterns = ", ".join(f"{k}={v}" for k, v in totals.items())

    print("### Lint gate coverage (P-02)")
    print(f"- dangerous patterns: {len(totals)} patterns, {dangerous['files_scanned']} Kotlin files scanned, "
          f"{dangerous['grand_total']} legacy hits frozen ({patterns}); "
          "gate: `python3 scripts/check_dangerous_patterns.py --baseline config/lint/dangerous-patterns-baseline.json`")
    print(f"- detekt: 1.23.8 default config (`buildUponDefaultConfig=true`), {len(detekt_ids)} legacy findings "
          f"frozen across {len(detekt_rules)} rules; gate: `cd src/android && ./gradlew :app:detekt --no-daemon`")
    print(f"- Kotlin compiler warnings ledger: {warnings['total']} legacy warnings in "
          f"{warnings['files_with_warnings']} files; gate: `scripts/check_kotlin_warnings.py` on the JVM job log "
          "(new warning fails, line/column shifts ignored)")
    print(f"- Rust: miniscore ({rust_core} .rs files) + minisd ({rust_daemon} .rs files); "
          "gates: `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings` "
          "(miniscore also `--features jni`)")
    print(f"- Swift: [НП] — {swift_files} `.swift` files not gated (no Swift toolchain/Xcode on Linux runner; "
          "`swift` job intentionally skipped, not green)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
