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
    arch_baseline = json.loads(
        (CONFIG.parent / "architecture" / "baseline.json").read_text(encoding="utf-8")
    )
    room_baseline = json.loads(
        (CONFIG.parent / "room" / "schema-baseline.json").read_text(encoding="utf-8")
    )
    test_manifest = json.loads(
        (CONFIG.parent / "tests" / "manifest.json").read_text(encoding="utf-8")
    )
    coverage_baseline = json.loads(
        (CONFIG.parent / "coverage" / "baseline.json").read_text(encoding="utf-8")
    )
    detekt_xml = (CONFIG / "detekt-baseline.xml").read_text(encoding="utf-8")
    detekt_ids = re.findall(r"<ID>([^<]+)</ID>", detekt_xml)
    detekt_rules = sorted({i.split(":", 1)[0] for i in detekt_ids})
    rust_core = len(list((REPO_ROOT / "src/native/miniscore/src").rglob("*.rs")))
    rust_daemon = len(list((REPO_ROOT / "src/native/minisd/src").rglob("*.rs")))
    swift_files = len(list((REPO_ROOT / "src/ios").rglob("*.swift")))
    totals = dangerous["totals"]
    patterns = ", ".join(f"{k}={v}" for k, v in totals.items())

    print("### Lint gate coverage (P-02/P-03/P-04/P-05/P-06/P-08)")
    print(f"- dangerous patterns: {len(totals)} patterns, {dangerous['files_scanned']} Kotlin files scanned, "
          f"{dangerous['grand_total']} legacy hits frozen ({patterns}); "
          "gate: `python3 scripts/check_dangerous_patterns.py --baseline config/lint/dangerous-patterns-baseline.json`")
    print(f"- detekt: 1.23.8 default config (`buildUponDefaultConfig=true`), {len(detekt_ids)} legacy findings "
          f"frozen across {len(detekt_rules)} rules; gate: `cd src/android && ./gradlew :app:detekt --no-daemon`")
    print(f"- Kotlin compiler warnings ledger: {warnings['total']} legacy warnings in "
          f"{warnings['files_with_warnings']} files across main + unit test + androidTest; "
          "gate: `scripts/check_kotlin_warnings.py` on the JVM job log "
          "(new warning fails, line/column shifts ignored, empty/taskless log fail-closed)")
    arch_counts = arch_baseline.get("summary", {}).get("by_rule", {})
    kt_main = len(list((REPO_ROOT / "src/android/app/src/main/java").rglob("*.kt")))
    print(f"- architecture (P-03): 5 rules (unmanaged-package, layer-direction, deep-import, cycles, "
          f"max-file-lines=800), {kt_main} Kotlin files; {len(arch_baseline.get('exceptions', []))} "
          f"legacy exceptions (layer={arch_counts.get('layer-direction', 0)}, "
          f"cycles={arch_counts.get('cycles', 0)}, size={arch_counts.get('max-file-lines', 0)}); "
          "gate: `python3 scripts/check_architecture.py --baseline config/architecture/baseline.json` "
          "+ changed closure; tests: `python3 -m unittest discover -s scripts/tests -v`")
    room_summary = ", ".join(
        f"{name.rsplit('.', 1)[-1]} v{meta['version']} "
        f"({len(meta['entities'])} tables, "
        f"{sum(len(entity['columns']) for entity in meta['entities'].values())} columns)"
        for name, meta in sorted(room_baseline["databases"].items())
    )
    room_versions = {
        name.rsplit(".", 1)[-1]: meta["version"]
        for name, meta in room_baseline["databases"].items()
    }
    print(f"- Room schema (P-04): exportSchema=true; schema JSON 1..{room_versions.get('AppDatabase', '?')} "
          f"(AppDatabase) and 1..{room_versions.get('ProviderDatabase', '?')} (ProviderDatabase) "
          "in `src/android/app/schemas`; MigrationTestHelper "
          f"migration tests run in JVM (Robolectric); baseline ratchet {room_summary}; "
          "gate: `python3 scripts/check_room_schema_ratchet.py --baseline "
          "config/room/schema-baseline.json`; committed schema diff check in JVM job")
    test_files = sum(int(suite.get("files", 0)) for suite in test_manifest.get("suites", []))
    test_count = sum(int(suite.get("tests", 0)) for suite in test_manifest.get("suites", []))
    unrun = [
        suite["id"]
        for suite in test_manifest.get("suites", [])
        if suite.get("execution") != "full"
    ]
    jvm_floor = coverage_baseline["jvm"]["floors"]["overall_line_percent"]
    rust_floors = coverage_baseline["rust"]["floors"]
    print(f"- tests (P-05): manifest {len(test_manifest.get('suites', []))} suites / "
          f"{test_files} files / {test_count} test functions; unrun: "
          f"{', '.join(unrun) if unrun else 'none'} (explicit [НП], never green); "
          "gate: `python3 scripts/check_test_manifest.py --check-doc`; "
          "actual JVM counts from XML are printed by the JVM job")
    print(f"- coverage (P-05): JVM JaCoCo overall line floor {jvm_floor:.2f}% + critical "
          f"engine/data/provider floors; Rust llvm-cov floors miniscore "
          f"{rust_floors.get('miniscore_line_percent', 0):.2f}% / minisd "
          f"{rust_floors.get('minisd_line_percent', 0):.2f}%; "
          "gate: `python3 scripts/check_coverage.py` against "
          "`config/coverage/baseline.json`; baseline/policy in `docs/COVERAGE.md`")
    release_test_count = len(re.findall(
        r"^\s*def test_",
        (REPO_ROOT / "scripts/tests/test_check_release_boundary.py").read_text(encoding="utf-8"),
        re.M,
    ))
    print(f"- release boundary (P-06): EncryptedPrefsFactory fail-closed (no plaintext fallback); "
          "release signing external/unsigned (no debug key); cleartext loopback-only; "
          "release lint enabled; shrinkResources + ABI splits (arm64-v8a present, no universal APK); "
          f"gate: `python3 scripts/check_release_boundary.py` ({release_test_count} regression tests)")
    print(f"- docs/process (P-08): link-check `python3 scripts/check_docs_links.py`; "
          "push/HEAD guard `python3 scripts/check_push_guard.py --target HEAD` "
          "(pre-push hook `.githooks/pre-push`); freshness/default branch via "
          "`python3 scripts/check_workspace_freshness.py` with the one resolver "
          "in `scripts/git_policy.py`; tests in `scripts/tests/test_git_guard.py` "
          "and `scripts/tests/test_check_docs_links.py`")
    print(f"- Rust: miniscore ({rust_core} .rs files) + minisd ({rust_daemon} .rs files); "
          "gates: `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings` "
          "(miniscore also `--features jni`); coverage via `scripts/rust_coverage.py`")
    print(f"- Swift/iOS: [НП] — {swift_files} `.swift` files, iOS XCTest/XCUITest not run "
          "(no macOS/Xcode on Linux runner; iOS/Swift job intentionally skipped, not green)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
