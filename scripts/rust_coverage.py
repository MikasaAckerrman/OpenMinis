#!/usr/bin/env python3
"""[P-05] Measure Rust line coverage with rustc -C instrument-coverage + llvm-cov.

Runs the crate's `cargo test` with coverage instrumentation, merges `.profraw`
files through `llvm-profdata`, exports via `llvm-cov`, filters to the crate's
own `src/` production files (test-support files excluded), and writes a compact
JSON summary for `scripts/check_coverage.py`.

This avoids adding a cargo subcommand dependency: the LLVM tools shipped with
the Rust toolchain (`llvm-tools-preview`) or system `llvm-profdata`/`llvm-cov`
are enough.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
EXCLUDED_BASENAMES = {"tests.rs", "mock_tests.rs"}
EXCLUDED_SUFFIXES = ("_tests.rs", "_vectors.rs")


class RustCoverageError(Exception):
    pass


def rustc_host() -> str:
    try:
        out = subprocess.check_output(
            ["rustc", "-vV"], text=True, stderr=subprocess.STDOUT
        )
    except (OSError, subprocess.CalledProcessError) as exc:
        raise RustCoverageError(f"cannot query rustc: {exc}")
    for line in out.splitlines():
        if line.startswith("host:"):
            return line.split(":", 1)[1].strip()
    raise RustCoverageError("rustc -vV did not report a host target")


def find_llvm_tool(name: str) -> str:
    env_name = "LLVM_PROFDATA" if name == "llvm-profdata" else "LLVM_COV"
    override = os.environ.get(env_name)
    if override:
        if not Path(override).is_file():
            raise RustCoverageError(f"{env_name} does not exist: {override}")
        return override
    try:
        sysroot = subprocess.check_output(
            ["rustc", "--print", "sysroot"], text=True, stderr=subprocess.STDOUT
        ).strip()
    except (OSError, subprocess.CalledProcessError) as exc:
        raise RustCoverageError(f"cannot query rustc sysroot: {exc}")
    host = rustc_host()
    toolchain_tool = (
        Path(sysroot) / "lib" / "rustlib" / host / "bin" / name
    )
    if toolchain_tool.is_file():
        return str(toolchain_tool)
    system_tool = shutil.which(name)
    if system_tool:
        return system_tool
    raise RustCoverageError(
        f"{name} not found in rustup toolchain ({toolchain_tool}) or PATH; "
        "install the llvm-tools-preview rustup component"
    )


def is_test_support(path: str) -> bool:
    base = path.rsplit("/", 1)[-1]
    return base in EXCLUDED_BASENAMES or base.endswith(EXCLUDED_SUFFIXES)


def parse_test_executables(json_lines: str) -> list:
    executables = []
    for line in json_lines.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            message = json.loads(line)
        except json.JSONDecodeError:
            continue
        if message.get("reason") != "compiler-artifact":
            continue
        executable = message.get("executable")
        if not executable:
            continue
        profile = message.get("profile") or {}
        if profile.get("test") is False:
            continue
        executables.append(executable)
    # Preserve order, drop duplicates.
    return list(dict.fromkeys(executables))


def measure(crate: str, offline: bool, keep_temp: bool) -> dict:
    crate_dir = REPO_ROOT / "src" / "native" / crate
    crate_src = (crate_dir / "src").resolve()
    if not (crate_dir / "Cargo.toml").is_file():
        raise RustCoverageError(f"crate not found: {crate_dir}")

    profdata = find_llvm_tool("llvm-profdata")
    llvm_cov = find_llvm_tool("llvm-cov")
    cargo_bin = os.environ.get("CARGO", "cargo")
    tmp = Path(tempfile.mkdtemp(prefix=f"rustcov-{crate}-"))
    try:
        env = os.environ.copy()
        rustflags = env.get("RUSTFLAGS", "").strip()
        env["RUSTFLAGS"] = (rustflags + " -C instrument-coverage").strip()
        env["LLVM_PROFILE_FILE"] = str(tmp / "%p-%m.profraw")
        cargo_args = ["test"]
        if offline:
            cargo_args.append("--offline")

        build = subprocess.run(
            [cargo_bin, *cargo_args, "--no-run", "--message-format=json"],
            cwd=crate_dir,
            env=env,
            capture_output=True,
            text=True,
        )
        if build.returncode != 0:
            sys.stderr.write(build.stderr[-8000:])
            raise RustCoverageError(
                f"cargo test --no-run failed for {crate} (rc={build.returncode})"
            )
        executables = parse_test_executables(build.stdout)
        if not executables:
            raise RustCoverageError(f"no test executables reported for {crate}")

        run = subprocess.run(
            [cargo_bin, *cargo_args],
            cwd=crate_dir,
            env=env,
        )
        if run.returncode != 0:
            raise RustCoverageError(
                f"cargo test failed for {crate} (rc={run.returncode})"
            )

        profraw = sorted(tmp.glob("*.profraw"))
        if not profraw:
            raise RustCoverageError(f"no .profraw files produced for {crate}")
        merged = tmp / "merged.profdata"
        merge = subprocess.run(
            [profdata, "merge", "-sparse", *map(str, profraw), "-o", str(merged)],
            capture_output=True,
            text=True,
        )
        if merge.returncode != 0:
            sys.stderr.write(merge.stderr[-4000:])
            raise RustCoverageError("llvm-profdata merge failed")

        export_cmd = [
            llvm_cov,
            "export",
            "-summary-only",
            f"-instr-profile={merged}",
        ]
        for executable in executables:
            export_cmd.extend(["--object", executable])
        export = subprocess.run(export_cmd, capture_output=True, text=True)
        if export.returncode != 0:
            sys.stderr.write(export.stderr[-4000:])
            raise RustCoverageError("llvm-cov export failed")
        try:
            raw = json.loads(export.stdout)
            files = raw["data"][0]["files"]
        except (json.JSONDecodeError, KeyError, IndexError) as exc:
            raise RustCoverageError(f"cannot parse llvm-cov export: {exc}")

        kept = []
        repo_root = REPO_ROOT.resolve()
        for entry in files:
            filename = entry.get("filename")
            if not filename:
                continue
            canonical = Path(filename).resolve()
            if not str(canonical).startswith(str(crate_src) + os.sep):
                continue
            if is_test_support(str(canonical)):
                continue
            try:
                display = canonical.relative_to(repo_root).as_posix()
            except ValueError:
                display = canonical.as_posix()
            lines = entry.get("summary", {}).get("lines", {})
            kept.append({
                "filename": display,
                "count": int(lines.get("count", 0)),
                "covered": int(lines.get("covered", 0)),
            })
        kept.sort(key=lambda item: item["filename"])
        total = sum(item["count"] for item in kept)
        covered = sum(item["covered"] for item in kept)
        if total == 0:
            raise RustCoverageError(f"{crate}: no own-source lines in {len(kept)} files")
        return {
            "crate": crate,
            "tool": "llvm-cov",
            "source_root": f"src/native/{crate}/src",
            "lines": {
                "count": total,
                "covered": covered,
                "percent": round(100.0 * covered / total, 2),
            },
            "files": kept,
        }
    finally:
        if keep_temp:
            print(f"kept coverage temp dir: {tmp}")
        else:
            shutil.rmtree(tmp, ignore_errors=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="[P-05] Rust coverage measurement")
    parser.add_argument("--crate", required=True, help="crate under src/native/")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--keep-temp", action="store_true")
    args = parser.parse_args()

    try:
        summary = measure(args.crate, args.offline, args.keep_temp)
    except RustCoverageError as exc:
        print(f"RUST COVERAGE ERROR: {exc}", file=sys.stderr)
        return 1
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(
        f"Rust coverage ({args.crate}): "
        f"{summary['lines']['covered']}/{summary['lines']['count']} lines "
        f"({summary['lines']['percent']:.2f}%), "
        f"{len(summary['files'])} own-source files -> {args.out}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
