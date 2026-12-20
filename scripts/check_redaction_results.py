#!/usr/bin/env python3
"""[P-39][ZC-DQ-029] Explicit CI gate for the log-redaction JUnit suites.

The full JVM job already fails on any red test, but this step makes the
redaction contract a named gate: both SecretRedactionTest and
OAuthLogRedactionTest must have produced XML results with tests run and zero
failures/errors/skipped tests.
"""
from __future__ import annotations

import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REQUIRED_SUITES = (
    "com.openminis.app.logging.SecretRedactionTest",
    "com.openminis.app.auth.OAuthLogRedactionTest",
)


def check(junit_dir: Path) -> tuple[dict[str, dict[str, int]], list[str]]:
    summary: dict[str, dict[str, int]] = {}
    errors: list[str] = []
    if not junit_dir.is_dir():
        return summary, [f"JUnit result directory is missing: {junit_dir}"]
    for suite in REQUIRED_SUITES:
        path = junit_dir / f"TEST-{suite}.xml"
        if not path.is_file():
            errors.append(f"redaction suite result is missing: {path.name}")
            continue
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as exc:
            errors.append(f"{path.name}: invalid XML: {exc}")
            continue
        count = {
            "tests": int(root.attrib.get("tests", 0)),
            "failures": int(root.attrib.get("failures", 0)),
            "errors": int(root.attrib.get("errors", 0)),
            "skipped": int(root.attrib.get("skipped", 0)),
        }
        summary[suite] = count
        if count["tests"] <= 0:
            errors.append(f"{suite}: no tests were executed")
        if count["failures"] or count["errors"]:
            errors.append(
                f"{suite}: failures={count['failures']} errors={count['errors']}"
            )
        if count["skipped"]:
            errors.append(f"{suite}: skipped={count['skipped']} (redaction tests must run)")
    return summary, errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--junit-dir", type=Path, required=True)
    args = parser.parse_args()
    summary, errors = check(args.junit_dir)
    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        print(f"redaction tests gate FAILED ({len(errors)} error(s))", file=sys.stderr)
        return 1
    total = sum(item["tests"] for item in summary.values())
    print(
        "redaction tests gate OK: "
        + ", ".join(f"{suite.rsplit('.', 1)[-1]}={item['tests']}" for suite, item in summary.items())
        + f" (total {total})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
