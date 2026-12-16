#!/usr/bin/env python3
"""[P-05] Coverage floor gate for JVM JaCoCo and Rust llvm-cov reports.

Reads `config/coverage/baseline.json` and checks measured line-coverage floors:

* JVM: parses the JaCoCo XML report, counts only source files that actually
  exist under `src/android/app/src/main/java` (generated `*_Impl.java`, R,
  BuildConfig and compiler-emitted sourcefile entries are ignored), and checks
  overall plus critical package floors (`engine`, `data`, `provider`).
* Rust: reads the compact JSON produced by `scripts/rust_coverage.py` and
  checks the crate's own-source line floor (miniscore/minisd).

The gate fails closed on missing/malformed reports or below-floor metrics.
No baseline is written automatically; baseline changes are reviewed.
"""
import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASELINE = REPO_ROOT / "config" / "coverage" / "baseline.json"
DEFAULT_JVM_SOURCE_ROOT = REPO_ROOT / "src" / "android" / "app" / "src" / "main" / "java"


class CoverageError(Exception):
    pass


def load_baseline(path: Path) -> dict:
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise CoverageError(f"cannot read baseline {path}: {exc}")
    if not isinstance(doc, dict):
        raise CoverageError(f"{path}: baseline must be a JSON object")
    return doc


def counter_map(element) -> dict:
    result = {}
    for counter in element.findall("counter"):
        kind = counter.attrib.get("type")
        if kind:
            result[kind] = (
                int(counter.attrib.get("missed", 0)),
                int(counter.attrib.get("covered", 0)),
            )
    return result


def percent(covered: int, total: int) -> float:
    return (100.0 * covered / total) if total else 0.0


def parse_jacoco(xml_path: Path, source_root: Path) -> dict:
    try:
        root = ET.parse(xml_path).getroot()
    except (OSError, ET.ParseError) as exc:
        raise CoverageError(f"cannot parse JaCoCo XML {xml_path}: {exc}")
    if root.tag != "report":
        raise CoverageError(f"{xml_path}: unexpected root element {root.tag!r}")

    source_root = source_root.resolve()
    lines_total = lines_covered = 0
    branches_total = branches_covered = 0
    matched_files = 0
    packages = {}
    for package in root.findall("package"):
        pkg_name = package.attrib.get("name")
        if not pkg_name:
            continue
        for sourcefile in package.findall("sourcefile"):
            name = sourcefile.attrib.get("name")
            if not name:
                continue
            source_path = source_root / pkg_name / name
            if not source_path.is_file():
                # Generated Room *_Impl, R/BuildConfig and compiler-emitted
                # sourcefile entries are not repository sources.
                continue
            matched_files += 1
            counters = counter_map(sourcefile)
            missed, covered = counters.get("LINE", (0, 0))
            b_missed, b_covered = counters.get("BRANCH", (0, 0))
            lines_total += missed + covered
            lines_covered += covered
            branches_total += b_missed + b_covered
            branches_covered += b_covered
            bucket = packages.setdefault(pkg_name, {
                "lines_total": 0,
                "lines_covered": 0,
                "branches_total": 0,
                "branches_covered": 0,
            })
            bucket["lines_total"] += missed + covered
            bucket["lines_covered"] += covered
            bucket["branches_total"] += b_missed + b_covered
            bucket["branches_covered"] += b_covered

    if matched_files == 0 or lines_total == 0:
        raise CoverageError(
            f"{xml_path}: no matching source files under {source_root} "
            f"(matched_files={matched_files}, lines_total={lines_total})"
        )
    return {
        "source_files": matched_files,
        "lines_total": lines_total,
        "lines_covered": lines_covered,
        "line_percent": round(percent(lines_covered, lines_total), 2),
        "branches_total": branches_total,
        "branches_covered": branches_covered,
        "branch_percent": round(percent(branches_covered, branches_total), 2),
        "packages": packages,
    }


def package_metrics(metrics: dict, prefix: str) -> dict:
    lines_total = lines_covered = branches_total = branches_covered = 0
    for name, bucket in metrics["packages"].items():
        if name == prefix or name.startswith(prefix + "/"):
            lines_total += bucket["lines_total"]
            lines_covered += bucket["lines_covered"]
            branches_total += bucket["branches_total"]
            branches_covered += bucket["branches_covered"]
    return {
        "lines_total": lines_total,
        "lines_covered": lines_covered,
        "line_percent": round(percent(lines_covered, lines_total), 2),
        "branches_total": branches_total,
        "branches_covered": branches_covered,
        "branch_percent": round(percent(branches_covered, branches_total), 2),
    }


def check_jvm(baseline: dict, xml_path: Path, source_root: Path) -> tuple:
    jvm = baseline.get("jvm") or {}
    floors = jvm.get("floors") or {}
    if not isinstance(floors, dict):
        raise CoverageError("baseline.jvm.floors missing or not an object")
    overall_floor = floors.get("overall_line_percent")
    if not isinstance(overall_floor, (int, float)):
        raise CoverageError("baseline.jvm.floors.overall_line_percent missing")
    package_floors = floors.get("packages") or {}
    if not isinstance(package_floors, dict) or not package_floors:
        raise CoverageError("baseline.jvm.floors.packages missing or empty")

    metrics = parse_jacoco(xml_path, source_root)
    errors = []
    if metrics["line_percent"] + 1e-9 < overall_floor:
        errors.append(
            f"JVM overall line coverage {metrics['line_percent']:.2f}% "
            f"< floor {overall_floor:.2f}%"
        )
    package_details = {}
    for prefix, floor in sorted(package_floors.items()):
        pkg_metrics = package_metrics(metrics, prefix)
        if pkg_metrics["lines_total"] == 0:
            errors.append(f"JVM critical package has no matching sources: {prefix}")
            continue
        package_details[prefix] = pkg_metrics
        if pkg_metrics["line_percent"] + 1e-9 < float(floor):
            errors.append(
                f"JVM package {prefix} line coverage {pkg_metrics['line_percent']:.2f}% "
                f"< floor {float(floor):.2f}%"
            )
    return metrics, package_details, errors


def read_rust_summary(json_path: Path, crate: str) -> dict:
    try:
        doc = json.loads(json_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise CoverageError(f"cannot read Rust coverage JSON {json_path}: {exc}")
    if doc.get("crate") != crate:
        raise CoverageError(
            f"{json_path}: crate={doc.get('crate')!r} does not match --rust-crate {crate!r}"
        )
    lines = doc.get("lines")
    if not isinstance(lines, dict):
        raise CoverageError(f"{json_path}: missing lines summary")
    total = int(lines.get("count", 0))
    covered = int(lines.get("covered", 0))
    if total <= 0:
        raise CoverageError(f"{json_path}: zero covered-line denominator")
    return {
        "crate": crate,
        "lines_total": total,
        "lines_covered": covered,
        "line_percent": round(percent(covered, total), 2),
        "source_files": len(doc.get("files") or []),
    }


def check_rust(baseline: dict, crate: str, json_path: Path) -> tuple:
    metrics = read_rust_summary(json_path, crate)
    rust = baseline.get("rust") or {}
    floors = rust.get("floors") or {}
    key = f"{crate}_line_percent"
    floor = floors.get(key)
    if not isinstance(floor, (int, float)):
        raise CoverageError(f"baseline.rust.floors.{key} missing")
    errors = []
    if metrics["line_percent"] + 1e-9 < float(floor):
        errors.append(
            f"Rust {crate} line coverage {metrics['line_percent']:.2f}% "
            f"< floor {float(floor):.2f}%"
        )
    return metrics, float(floor), errors


def main() -> int:
    parser = argparse.ArgumentParser(description="[P-05] coverage floor gate")
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--jvm-xml", type=Path, default=None)
    parser.add_argument("--source-root", type=Path, default=DEFAULT_JVM_SOURCE_ROOT)
    parser.add_argument("--rust-crate", default=None)
    parser.add_argument("--rust-json", type=Path, default=None)
    args = parser.parse_args()

    if args.jvm_xml is None and args.rust_json is None:
        print(
            "COVERAGE ERROR: provide --jvm-xml and/or --rust-crate/--rust-json",
            file=sys.stderr,
        )
        return 1
    if (args.rust_crate is None) != (args.rust_json is None):
        print(
            "COVERAGE ERROR: --rust-crate and --rust-json must be used together",
            file=sys.stderr,
        )
        return 1

    try:
        baseline = load_baseline(args.baseline)
        errors = []
        if args.jvm_xml is not None:
            metrics, package_details, jvm_errors = check_jvm(
                baseline, args.jvm_xml, args.source_root
            )
            errors.extend(jvm_errors)
            package_text = ", ".join(
                f"{prefix.rsplit('/', 1)[-1]}={detail['line_percent']:.2f}%"
                for prefix, detail in sorted(package_details.items())
            )
            print(
                f"JVM coverage: {metrics['lines_covered']}/{metrics['lines_total']} lines "
                f"({metrics['line_percent']:.2f}%), branches "
                f"{metrics['branches_covered']}/{metrics['branches_total']} "
                f"({metrics['branch_percent']:.2f}%), {metrics['source_files']} source files; "
                f"critical packages: {package_text}"
            )
        if args.rust_json is not None:
            rust_metrics, floor, rust_errors = check_rust(
                baseline, args.rust_crate, args.rust_json
            )
            errors.extend(rust_errors)
            print(
                f"Rust coverage ({args.rust_crate}): "
                f"{rust_metrics['lines_covered']}/{rust_metrics['lines_total']} lines "
                f"({rust_metrics['line_percent']:.2f}%, floor {floor:.2f}%), "
                f"{rust_metrics['source_files']} source files"
            )
    except CoverageError as exc:
        print(f"COVERAGE ERROR: {exc}", file=sys.stderr)
        return 1

    if errors:
        print(f"COVERAGE FAILED: {len(errors)} error(s)", file=sys.stderr)
        for error in errors:
            print(f"  {error}", file=sys.stderr)
        return 1
    print("coverage floor gate OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
