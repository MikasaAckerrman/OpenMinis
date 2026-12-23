#!/usr/bin/env python3
"""[P-42] Baseline manifest, scenario plans and Evidence Gate for Minis perf work.

Stdlib-only harness. Static subcommands (scenarios, manifest, verify-manifest,
inventory, summarize) are safe and do not touch a device or build an APK.
run-scenario refuses to execute device/APK commands unless the matching
sanction flag is passed explicitly (--g2-sanctioned / --g3-sanctioned).
Manual scenarios (S2-S5) require --interactive to pause between per_run and
collect; duration scenarios (S6) wait duration_s seconds per run.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import re
import statistics
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SCENARIOS = REPO_ROOT / "config" / "perf" / "scenarios.json"
INVENTORY_ROOTS = (
    "src/android/app/src/main/assets",
    "src/android/app/src/main/jniLibs",
)
SCENARIO_IDS = ("S1", "S2", "S3", "S4", "S5", "S6", "S7")
MIN_RUNS = {"S1": 10, "S2": 10, "S3": 5, "S4": 5, "S5": 10, "S6": 5, "S7": 1}
S2_VARIANTS = ["session-100", "session-400", "session-1000"]
MANUAL_WAIT_SCENARIOS = ("S2", "S3", "S4", "S5")
S6_MIN_DURATION_S = 600
DEVICE_KEYS = (
    "build_type",
    "version_code",
    "device_model",
    "android_version",
    "thermal_status",
    "battery_pct",
    "screen_state",
)
SHA1_RE = re.compile(r"^[0-9a-f]{40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
PLACEHOLDER_RE = re.compile(r"\$\{([A-Z0-9_]+)\}")


class EvidenceError(Exception):
    """Invalid evidence or harness usage (exit code 2)."""


class SanctionError(EvidenceError):
    """A device/APK command was requested without the matching gate sanction."""


def _utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


# ---------------------------------------------------------------------------
# Scenario configuration and command planning
# ---------------------------------------------------------------------------


def load_scenarios(path: Path = DEFAULT_SCENARIOS) -> dict:
    path = Path(path)
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise EvidenceError(f"cannot read scenarios {path}: {exc}") from exc
    if not isinstance(doc, dict) or doc.get("schema") != 1:
        raise EvidenceError(f"{path}: schema must be 1")
    scenarios = doc.get("scenarios")
    if not isinstance(scenarios, list) or [
        s.get("id") for s in scenarios if isinstance(s, dict)
    ] != list(SCENARIO_IDS):
        raise EvidenceError(f"{path}: scenarios must be S1..S7 in order")
    for scenario in scenarios:
        sid = scenario["id"]
        gate = scenario.get("gate")
        if gate not in ("G2", "G3"):
            raise EvidenceError(f"{path}: {sid}: gate must be G2 or G3")
        required = MIN_RUNS[sid]
        min_runs = scenario.get("min_runs")
        if not isinstance(min_runs, int) or isinstance(min_runs, bool) or min_runs < required:
            raise EvidenceError(f"{path}: {sid}: min_runs must be >= {required}")
        for key in ("title", "metric", "fixture"):
            if not isinstance(scenario.get(key), str) or not scenario[key].strip():
                raise EvidenceError(f"{path}: {sid}: missing {key}")
        if sid != "S7" and not scenario.get("logcat_tags"):
            raise EvidenceError(f"{path}: {sid}: logcat_tags must be non-empty")
        variants = scenario.get("variants")
        if variants is not None:
            if (
                not isinstance(variants, list)
                or not variants
                or not all(isinstance(v, str) and v.strip() for v in variants)
                or len(set(variants)) != len(variants)
            ):
                raise EvidenceError(
                    f"{path}: {sid}: variants must be a non-empty list of unique names"
                )
        if sid == "S2" and variants != S2_VARIANTS:
            raise EvidenceError(
                f"{path}: S2: variants must be {S2_VARIANTS}"
            )
        wait_mode = scenario.get("wait_mode")
        if wait_mode is not None and wait_mode not in ("manual", "duration"):
            raise EvidenceError(
                f"{path}: {sid}: wait_mode must be 'manual' or 'duration'"
            )
        manual_action = scenario.get("manual_action", "")
        if wait_mode == "manual" and (
            not isinstance(manual_action, str) or not manual_action.strip()
        ):
            raise EvidenceError(
                f"{path}: {sid}: wait_mode manual requires manual_action"
            )
        duration_s = scenario.get("duration_s")
        if wait_mode == "duration":
            if (
                isinstance(duration_s, bool)
                or not isinstance(duration_s, (int, float))
                or not math.isfinite(duration_s)
                or duration_s <= 0
            ):
                raise EvidenceError(
                    f"{path}: {sid}: wait_mode duration requires duration_s > 0"
                )
        elif duration_s is not None:
            raise EvidenceError(
                f"{path}: {sid}: duration_s requires wait_mode 'duration'"
            )
        if sid in MANUAL_WAIT_SCENARIOS and wait_mode != "manual":
            raise EvidenceError(
                f"{path}: {sid}: wait_mode must be 'manual'"
            )
        if sid == "S6":
            if wait_mode != "duration":
                raise EvidenceError(f"{path}: S6: wait_mode must be 'duration'")
            if duration_s < S6_MIN_DURATION_S:
                raise EvidenceError(
                    f"{path}: S6: duration_s must be >= {S6_MIN_DURATION_S}"
                )
        if sid in ("S1", "S7") and wait_mode is not None:
            raise EvidenceError(f"{path}: {sid}: wait_mode is not allowed")
        commands = scenario.get("commands")
        if not isinstance(commands, dict):
            raise EvidenceError(f"{path}: {sid}: commands must be an object")
        for phase in ("prepare", "per_run", "collect", "cleanup"):
            cmds = commands.get(phase, [])
            if not isinstance(cmds, list) or not all(
                isinstance(cmd, list) and all(isinstance(arg, str) for arg in cmd)
                for cmd in cmds
            ):
                raise EvidenceError(f"{path}: {sid}: commands.{phase} must be argv lists")
        if sid == "S7":
            static_cmds = commands.get("static", [])
            if not isinstance(static_cmds, list) or not static_cmds:
                raise EvidenceError(f"{path}: S7: commands.static must be non-empty")
    return doc


def scenario_by_id(doc: dict, scenario_id: str) -> dict:
    for scenario in doc["scenarios"]:
        if scenario["id"] == scenario_id:
            return scenario
    raise EvidenceError(f"unknown scenario {scenario_id}")


def scenario_variants(scenario: dict) -> list[str]:
    return list(scenario.get("variants") or [])


def scenario_required_runs(scenario: dict) -> int:
    """Total runs required: min_runs per declared variant (S2: 30)."""
    variants = scenario_variants(scenario)
    return scenario["min_runs"] * max(1, len(variants))


def scenario_run_variant(scenario: dict, run_index: int) -> str | None:
    """Assign contiguous blocks of min_runs to each variant (S2: 1-10/11-20/21-30)."""
    variants = scenario_variants(scenario)
    if not variants:
        return None
    block = run_index // scenario["min_runs"]
    return variants[block % len(variants)]


def default_env(overrides: dict[str, str] | None = None) -> dict[str, str]:
    env = {
        "APP_ID": "com.openminis.app.clone",
        "APP_COMPONENT": "com.openminis.app.clone/com.openminis.app.MainActivity",
        "RPC_PORT": "5322",
        "LOCAL_RPC_PORT": "5322",
        "SERIAL": "",
        "RAW_LOG": "",
    }
    if overrides:
        env.update({k: v for k, v in overrides.items() if v is not None})
    if overrides and overrides.get("APP_ID") and not overrides.get("APP_COMPONENT"):
        env["APP_COMPONENT"] = (
            f"{overrides['APP_ID']}/com.openminis.app.MainActivity"
        )
    return env


def render_argv(argv: list[str], env: dict[str, str]) -> list[str]:
    def replace(match: re.Match[str]) -> str:
        name = match.group(1)
        if name not in env:
            raise EvidenceError(f"unknown placeholder ${{{name}}} in {argv!r}")
        return env[name]

    rendered = []
    for arg in argv:
        value = PLACEHOLDER_RE.sub(replace, arg)
        if PLACEHOLDER_RE.search(value):
            raise EvidenceError(f"unresolved placeholder in {arg!r}")
        rendered.append(value)
    return rendered


def plan_scenario(
    doc: dict,
    scenario_id: str,
    env: dict[str, str] | None = None,
) -> dict[str, Any]:
    scenario = scenario_by_id(doc, scenario_id)
    env = default_env(env)
    phases: dict[str, list[list[str]]] = {}
    for phase, cmds in scenario["commands"].items():
        phases[phase] = [render_argv(cmd, env) for cmd in cmds]
    return {
        "id": scenario["id"],
        "title": scenario["title"],
        "gate": scenario["gate"],
        "min_runs": scenario["min_runs"],
        "runs_required": scenario_required_runs(scenario),
        "variants": scenario_variants(scenario),
        "metric": scenario["metric"],
        "fixture": scenario["fixture"],
        "manual_action": scenario.get("manual_action", ""),
        "wait_mode": scenario.get("wait_mode"),
        "logcat_tags": scenario.get("logcat_tags", []),
        "duration_s": scenario.get("duration_s"),
        "apk_status": scenario.get("apk_status"),
        "commands": phases,
    }


def format_plan(plan: dict[str, Any]) -> str:
    lines = [
        f"{plan['id']} — {plan['title']}",
        f"  gate={plan['gate']} min_runs={plan['min_runs']} "
        f"runs_required={plan['runs_required']} metric={plan['metric']}",
        f"  fixture: {plan['fixture']}",
    ]
    if plan.get("variants"):
        lines.append(
            f"  variants: {', '.join(plan['variants'])} "
            f"(min_runs per variant: {plan['min_runs']})"
        )
    if plan.get("wait_mode"):
        lines.append(f"  wait_mode: {plan['wait_mode']}")
    if plan.get("duration_s"):
        lines.append(f"  duration_s: {plan['duration_s']}")
    if plan.get("manual_action"):
        lines.append(f"  manual_action: {plan['manual_action']}")
    if plan.get("apk_status"):
        lines.append(f"  apk_status: {plan['apk_status']}")
    for phase, cmds in plan["commands"].items():
        if not cmds:
            continue
        lines.append(f"  {phase}:")
        for cmd in cmds:
            lines.append("    " + " ".join(_quote(arg) for arg in cmd))
    return "\n".join(lines)


def _quote(arg: str) -> str:
    if not arg or any(ch in arg for ch in " \t\n'\"{}"):
        return "'" + arg.replace("'", "'\\''") + "'"
    return arg


def run_scenario(
    doc: dict,
    scenario_id: str,
    *,
    execute: bool = False,
    g2_sanctioned: bool = False,
    g3_sanctioned: bool = False,
    env: dict[str, str] | None = None,
    runs: int = 1,
    raw_log: Path | None = None,
    interactive: bool = False,
    prompt_input: Callable[[str], str] | None = None,
    sleep_fn: Callable[[float], None] | None = None,
) -> dict[str, Any]:
    scenario = scenario_by_id(doc, scenario_id)
    plan = plan_scenario(doc, scenario_id, env)
    if not execute:
        return {"executed": False, "plan": plan}
    if scenario["gate"] == "G2" and not g2_sanctioned:
        raise SanctionError("G2 is not sanctioned: refusing device commands")
    if scenario["gate"] == "G3" and not g3_sanctioned:
        raise SanctionError("G3 is not sanctioned: refusing APK/device commands")
    if runs < 1:
        raise EvidenceError("runs must be >= 1")
    resolved_env = default_env(env)
    non_s7 = scenario["gate"] == "G2"
    if non_s7 and not resolved_env.get("SERIAL"):
        raise EvidenceError("SERIAL is required for G2 execution")
    required_runs = scenario_required_runs(scenario)
    if non_s7 and runs < required_runs:
        raise EvidenceError(
            f"{scenario_id}: runs={runs} is below the Evidence Gate minimum {required_runs}"
        )
    wait_mode = scenario.get("wait_mode")
    if wait_mode == "manual" and not interactive:
        raise EvidenceError(
            f"{scenario_id}: manual_action requires --interactive "
            "(pause between per_run and collect)"
        )
    phases = scenario["commands"]
    executed: list[dict[str, Any]] = []
    reader = prompt_input or input
    sleeper = sleep_fn or time.sleep

    def run_phase(phase: str, argv_list: list[list[str]], log_path: Path | None) -> None:
        for raw_argv in argv_list:
            argv = render_argv(raw_argv, resolved_env)
            proc = subprocess.run(argv, capture_output=True, text=True, check=False)
            executed.append({"phase": phase, "argv": argv, "exit_code": proc.returncode})
            if log_path is not None:
                with log_path.open("a", encoding="utf-8") as fh:
                    fh.write(f"\n### {scenario_id} {phase}: {' '.join(argv)}\n")
                    fh.write(proc.stdout)
                    if proc.stderr:
                        fh.write("\n--- stderr ---\n")
                        fh.write(proc.stderr)
            if proc.returncode != 0:
                raise EvidenceError(
                    f"{scenario_id} {phase} command failed (exit {proc.returncode}): {argv}"
                )

    def wait_phase(run_index: int, log_path: Path | None) -> None:
        if wait_mode == "manual":
            action = scenario.get("manual_action", "")
            variants = scenario_variants(scenario)
            variant = scenario_run_variant(scenario, run_index)
            if variant:
                variant_note = (
                    f" variant={variant} "
                    f"({scenario['min_runs']} runs per variant)"
                )
            elif variants:
                variant_note = f" variants={','.join(variants)}"
            else:
                variant_note = ""
            prompt = (
                f"[{scenario_id} run {run_index + 1}/{runs}{variant_note}] "
                f"{action}\nPress Enter to collect: "
            )
            try:
                reader(prompt)
            except EOFError as exc:
                raise EvidenceError(
                    f"{scenario_id}: manual wait aborted (stdin closed)"
                ) from exc
            wait_entry: dict[str, Any] = {
                "phase": "wait",
                "mode": "manual",
                "run": run_index + 1,
                "exit_code": 0,
            }
            if variant:
                wait_entry["variant"] = variant
            executed.append(wait_entry)
            if log_path is not None:
                variant_log = f", variant={variant}" if variant else ""
                with log_path.open("a", encoding="utf-8") as fh:
                    fh.write(
                        f"\n### {scenario_id} wait: manual action confirmed "
                        f"(run {run_index + 1}/{runs}{variant_log})\n"
                    )
        elif wait_mode == "duration":
            duration = float(scenario["duration_s"])
            sleeper(duration)
            executed.append(
                {
                    "phase": "wait",
                    "mode": "duration",
                    "run": run_index + 1,
                    "duration_s": duration,
                    "exit_code": 0,
                }
            )
            if log_path is not None:
                with log_path.open("a", encoding="utf-8") as fh:
                    fh.write(
                        f"\n### {scenario_id} wait: duration {duration}s elapsed "
                        f"(run {run_index + 1}/{runs})\n"
                    )

    if raw_log is not None:
        raw_log.parent.mkdir(parents=True, exist_ok=True)
    run_phase("static", phases.get("static", []), raw_log)
    run_phase("prepare", phases.get("prepare", []), raw_log)
    for index in range(runs):
        log_path = raw_log
        if raw_log is not None and runs > 1:
            log_path = raw_log.with_name(f"{raw_log.stem}.run{index + 1:02d}{raw_log.suffix}")
        run_phase("per_run", phases.get("per_run", []), log_path)
        wait_phase(index, log_path)
        run_phase("collect", phases.get("collect", []), log_path)
    run_phase("cleanup", phases.get("cleanup", []), raw_log)
    return {"executed": True, "scenario": scenario_id, "runs": runs, "commands": executed}


# ---------------------------------------------------------------------------
# Git baseline manifest
# ---------------------------------------------------------------------------


def _git_text(root: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(root), *args], capture_output=True, text=True, check=False
    )
    if proc.returncode != 0:
        raise EvidenceError(f"git {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.stdout.strip()


def _resolve_commit(root: Path, ref: str) -> str:
    return _git_text(root, "rev-parse", "--verify", f"{ref}^{{commit}}")


def _resolve_branch(root: Path, ref: str, commit: str, override: str | None) -> str:
    if override:
        return override
    if ref != commit and not SHA1_RE.match(ref):
        proc = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--abbrev-ref", ref],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0:
            branch = proc.stdout.strip()
            if branch and branch != "HEAD":
                return branch
    head = _git_text(root, "rev-parse", "HEAD")
    if commit == head:
        branch = _git_text(root, "rev-parse", "--abbrev-ref", "HEAD")
        if branch and branch != "HEAD":
            return branch
    proc = subprocess.run(
        [
            "git",
            "-C",
            str(root),
            "for-each-ref",
            "--format=%(refname:short)",
            "--contains",
            commit,
            "refs/heads",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    branches = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
    if branches:
        return branches[0]
    raise EvidenceError(
        f"cannot resolve branch for {ref}; pass --base-branch/--candidate-branch"
    )


def _device_block(device: dict | None) -> dict[str, Any]:
    if device is None:
        block: dict[str, Any] = {key: None for key in DEVICE_KEYS}
        block["status"] = "[НП] — G2/G3 not sanctioned; static baseline only"
        return block
    if not isinstance(device, dict):
        raise EvidenceError("device metadata must be a JSON object")
    missing = [key for key in DEVICE_KEYS if device.get(key) in (None, "")]
    if missing:
        raise EvidenceError(f"device metadata missing: {', '.join(missing)}")
    block = {key: device[key] for key in DEVICE_KEYS}
    block["status"] = "recorded"
    return block


def _scenario_statuses(doc: dict) -> dict[str, dict[str, Any]]:
    statuses = {}
    for scenario in doc["scenarios"]:
        sid = scenario["id"]
        reason = (
            "G2 not sanctioned"
            if scenario["gate"] == "G2"
            else "G3 not sanctioned (static source inventory available without APK)"
        )
        entry: dict[str, Any] = {
            "gate": scenario["gate"],
            "status": "[НП]",
            "reason": reason,
            "runs_required": scenario_required_runs(scenario),
            "runs": 0,
        }
        variants = scenario_variants(scenario)
        if variants:
            entry["variants"] = variants
            entry["min_runs_per_variant"] = scenario["min_runs"]
        if sid == "S7":
            entry["static_command"] = "python3 scripts/perf_evidence.py inventory"
        statuses[sid] = entry
    return statuses


def build_manifest(
    root: Path,
    base_ref: str,
    candidate_ref: str,
    *,
    base_branch: str | None = None,
    candidate_branch: str | None = None,
    device: dict | None = None,
    scenarios_doc: dict | None = None,
    g2_sanctioned: bool = False,
    g3_sanctioned: bool = False,
) -> dict[str, Any]:
    root = Path(root)
    doc = scenarios_doc or load_scenarios(DEFAULT_SCENARIOS)
    if device is not None and not (g2_sanctioned or g3_sanctioned):
        raise SanctionError(
            "device metadata requires --g2-sanctioned or --g3-sanctioned"
        )
    base_commit = _resolve_commit(root, base_ref)
    candidate_commit = _resolve_commit(root, candidate_ref)
    merge_base = _git_text(root, "merge-base", base_commit, candidate_commit)
    diff = subprocess.run(
        ["git", "-C", str(root), "diff", "--binary", base_commit, candidate_commit],
        capture_output=True,
        check=False,
    )
    if diff.returncode != 0:
        raise EvidenceError(
            f"git diff {base_commit} {candidate_commit} failed: "
            f"{diff.stderr.decode('utf-8', 'replace').strip()}"
        )
    return {
        "schema": 1,
        "particle": "P-42",
        "created_at": _utc_now(),
        "base": {
            "branch": _resolve_branch(root, base_ref, base_commit, base_branch),
            "commit": base_commit,
        },
        "candidate": {
            "branch": _resolve_branch(root, candidate_ref, candidate_commit, candidate_branch),
            "commit": candidate_commit,
        },
        "merge_base": merge_base,
        "diff_sha256": sha256_bytes(diff.stdout),
        "diff_bytes": len(diff.stdout),
        "gates": {
            "G2": "sanctioned" if g2_sanctioned else "not sanctioned",
            "G3": "sanctioned" if g3_sanctioned else "not sanctioned",
        },
        "device": _device_block(device),
        "scenarios": _scenario_statuses(doc),
    }


def validate_manifest(manifest: Any, scenarios_doc: dict | None = None) -> list[str]:
    doc = scenarios_doc or load_scenarios(DEFAULT_SCENARIOS)
    errors: list[str] = []
    if not isinstance(manifest, dict):
        return ["manifest must be a JSON object"]
    if manifest.get("schema") != 1:
        errors.append("schema must be 1")
    if not isinstance(manifest.get("particle"), str) or not manifest["particle"].strip():
        errors.append("particle must be a non-empty string")
    if not isinstance(manifest.get("created_at"), str) or not manifest["created_at"].strip():
        errors.append("created_at must be a non-empty string")
    for side in ("base", "candidate"):
        obj = manifest.get(side)
        if not isinstance(obj, dict):
            errors.append(f"{side} must be an object")
            continue
        branch = obj.get("branch")
        if not isinstance(branch, str) or not branch.strip() or branch.strip() == "HEAD":
            errors.append(f"{side}.branch must be an explicit branch name")
        commit = obj.get("commit")
        if not isinstance(commit, str) or not SHA1_RE.match(commit):
            errors.append(f"{side}.commit must be a 40-hex commit SHA")
    merge_base = manifest.get("merge_base")
    if not isinstance(merge_base, str) or not SHA1_RE.match(merge_base):
        errors.append("merge_base must be a 40-hex commit SHA")
    diff_sha = manifest.get("diff_sha256")
    if not isinstance(diff_sha, str) or not SHA256_RE.match(diff_sha):
        errors.append("diff_sha256 must be a 64-hex sha256")
    diff_bytes = manifest.get("diff_bytes")
    if not isinstance(diff_bytes, int) or isinstance(diff_bytes, bool) or diff_bytes < 0:
        errors.append("diff_bytes must be a non-negative integer")

    gates = manifest.get("gates")
    if not isinstance(gates, dict):
        errors.append("gates must be an object")
        gates = {}
    for gate in ("G2", "G3"):
        if gates.get(gate) not in ("sanctioned", "not sanctioned"):
            errors.append(f"gates.{gate} must be 'sanctioned' or 'not sanctioned'")

    device = manifest.get("device")
    static_only = False
    if not isinstance(device, dict):
        errors.append("device must be an object")
        device = {}
    else:
        status = device.get("status")
        if not isinstance(status, str) or not status.strip():
            errors.append("device.status must be a non-empty string")
        else:
            static_only = status.startswith("[НП]")
        for key in DEVICE_KEYS:
            if key not in device:
                errors.append(f"device.{key} is required (null only in [НП] static mode)")
            elif device[key] is None:
                if not static_only:
                    errors.append(f"device.{key} is required for a recorded device run")
            elif not str(device[key]).strip():
                errors.append(f"device.{key} must be non-empty")

    scenarios = manifest.get("scenarios")
    if not isinstance(scenarios, dict):
        errors.append("scenarios must be an object")
        scenarios = {}
    for scenario in doc["scenarios"]:
        sid = scenario["id"]
        required_runs = scenario_required_runs(scenario)
        variants = scenario_variants(scenario)
        entry = scenarios.get(sid)
        if not isinstance(entry, dict):
            errors.append(f"scenarios.{sid} is required")
            continue
        if entry.get("gate") != scenario["gate"]:
            errors.append(f"scenarios.{sid}.gate must be {scenario['gate']}")
        if variants:
            if entry.get("variants") != variants:
                errors.append(
                    f"scenarios.{sid}.variants must be {variants}"
                )
            if entry.get("min_runs_per_variant") != scenario["min_runs"]:
                errors.append(
                    f"scenarios.{sid}.min_runs_per_variant must be {scenario['min_runs']}"
                )
        runs_required = entry.get("runs_required")
        if (
            not isinstance(runs_required, int)
            or isinstance(runs_required, bool)
            or runs_required < required_runs
        ):
            errors.append(
                f"scenarios.{sid}.runs_required must be >= {required_runs}"
            )
        status = entry.get("status")
        if not isinstance(status, str) or not (
            status.startswith("[НП]") or status.startswith("[ИЗМ]")
        ):
            errors.append(f"scenarios.{sid}.status must start with [НП] or [ИЗМ]")
            continue
        if status.startswith("[НП]"):
            continue
        if static_only:
            errors.append(f"scenarios.{sid}: cannot be measured while device is [НП]")
        if gates.get(scenario["gate"]) != "sanctioned":
            errors.append(
                f"scenarios.{sid}: measured status requires {scenario['gate']} sanctioned"
            )
        runs = entry.get("runs")
        if not isinstance(runs, int) or isinstance(runs, bool) or runs < required_runs:
            errors.append(
                f"scenarios.{sid}.runs must be >= {required_runs} for a measured status"
            )
        raw_logs = entry.get("raw_logs")
        if not isinstance(raw_logs, list) or not raw_logs:
            errors.append(
                f"scenarios.{sid}: measured status requires raw_logs with sha256"
            )
        else:
            for index, raw in enumerate(raw_logs):
                if not isinstance(raw, dict):
                    errors.append(f"scenarios.{sid}.raw_logs[{index}] must be an object")
                    continue
                if not isinstance(raw.get("path"), str) or not raw["path"].strip():
                    errors.append(f"scenarios.{sid}.raw_logs[{index}].path is required")
                sha = raw.get("sha256")
                if not isinstance(sha, str) or not SHA256_RE.match(sha):
                    errors.append(
                        f"scenarios.{sid}.raw_logs[{index}].sha256 must be 64-hex"
                    )
    return errors


# ---------------------------------------------------------------------------
# Static S7 inventory
# ---------------------------------------------------------------------------


def _tracked_files(root: Path, roots: tuple[str, ...]) -> tuple[list[Path], bool]:
    proc = subprocess.run(
        ["git", "-C", str(root), "ls-files", "-z", "--", *roots],
        capture_output=True,
        check=False,
    )
    if proc.returncode == 0:
        rels = [part.decode("utf-8") for part in proc.stdout.split(b"\0") if part]
        listed = [Path(rel) for rel in rels if (root / rel).is_file()]
        return sorted(listed, key=lambda p: p.as_posix()), True
    files: list[Path] = []
    for rel_root in roots:
        base = root / rel_root
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if path.is_file() and "__pycache__" not in path.parts:
                files.append(path.relative_to(root))
    return files, False


def build_inventory(root: Path = REPO_ROOT) -> dict[str, Any]:
    root = Path(root)
    files, tracked_only = _tracked_files(root, INVENTORY_ROOTS)
    entries = []
    for rel in files:
        full = root / rel
        entries.append(
            {
                "path": rel.as_posix(),
                "size_bytes": full.stat().st_size,
                "sha256": sha256_file(full),
            }
        )
    entries.sort(key=lambda entry: entry["path"])
    groups = []
    for rel_root in INVENTORY_ROOTS:
        prefix = rel_root.rstrip("/") + "/"
        scoped = [entry for entry in entries if entry["path"].startswith(prefix)]
        if not scoped:
            continue
        children: dict[str, list[dict[str, Any]]] = {}
        for entry in scoped:
            relative = entry["path"][len(prefix):]
            parts = relative.split("/")
            child = parts[0] if len(parts) > 1 else relative
            children.setdefault(child, []).append(entry)
        child_rows = []
        for name in sorted(children):
            rows = children[name]
            digest_input = "".join(
                f"{row['sha256']}  {row['path']}\n" for row in rows
            ).encode("utf-8")
            child_rows.append(
                {
                    "name": name,
                    "files": len(rows),
                    "bytes": sum(row["size_bytes"] for row in rows),
                    "digest_sha256": sha256_bytes(digest_input),
                }
            )
        digest_input = "".join(
            f"{row['sha256']}  {row['path']}\n" for row in scoped
        ).encode("utf-8")
        groups.append(
            {
                "root": rel_root,
                "files": len(scoped),
                "bytes": sum(row["size_bytes"] for row in scoped),
                "digest_sha256": sha256_bytes(digest_input),
                "children": child_rows,
            }
        )
    return {
        "schema": 1,
        "particle": "P-42",
        "generated_at": _utc_now(),
        "scope": list(INVENTORY_ROOTS),
        "tracked_only": tracked_only,
        "totals": {
            "files": len(entries),
            "bytes": sum(entry["size_bytes"] for entry in entries),
        },
        "groups": groups,
        "entries": entries,
        "apk_inventory": {
            "status": "[НП]",
            "reason": "G3 not sanctioned — no APK was assembled, installed or inspected",
        },
    }


# ---------------------------------------------------------------------------
# Evidence Gate: raw sample verification and statistics
# ---------------------------------------------------------------------------


def percentile(values: list[float], p: float) -> float:
    if not values:
        raise EvidenceError("percentile of an empty sample set")
    ordered = sorted(values)
    if len(ordered) == 1:
        return float(ordered[0])
    rank = (len(ordered) - 1) * (p / 100.0)
    lower = math.floor(rank)
    upper = math.ceil(rank)
    if lower == upper:
        return float(ordered[int(rank)])
    fraction = rank - lower
    return float(ordered[lower] + (ordered[upper] - ordered[lower]) * fraction)


def _round(value: float) -> float:
    return round(float(value), 3)


def _safe_relative(base: Path, raw: str) -> Path:
    candidate = Path(raw)
    if candidate.is_absolute() or ".." in candidate.parts:
        raise EvidenceError(f"raw_log path must be relative to the sample dir: {raw!r}")
    resolved = (base / candidate).resolve()
    try:
        resolved.relative_to(base.resolve())
    except ValueError as exc:
        raise EvidenceError(f"raw_log escapes the sample dir: {raw!r}") from exc
    return resolved


def _read_samples(
    samples_dir: Path,
    scenario_id: str,
    expected_metric: str,
    allowed_variants: list[str],
) -> list[dict[str, Any]]:
    files = sorted(samples_dir.glob("run-*.json"))
    if not files:
        raise EvidenceError(
            f"[НП] {scenario_id}: no run-*.json samples in {samples_dir}"
        )
    rows: list[dict[str, Any]] = []
    for sample_file in files:
        try:
            sample = json.loads(sample_file.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise EvidenceError(f"cannot read sample {sample_file}: {exc}") from exc
        if not isinstance(sample, dict):
            raise EvidenceError(f"{sample_file.name}: sample must be a JSON object")
        if sample.get("scenario") != scenario_id:
            raise EvidenceError(
                f"{sample_file.name}: scenario {sample.get('scenario')!r} != {scenario_id!r}"
            )
        if sample.get("metric") != expected_metric:
            raise EvidenceError(
                f"{sample_file.name}: metric {sample.get('metric')!r} != {expected_metric!r}"
            )
        value = sample.get("value_ms")
        if (
            isinstance(value, bool)
            or not isinstance(value, (int, float))
            or not math.isfinite(value)
            or value < 0
        ):
            raise EvidenceError(f"{sample_file.name}: value_ms must be a finite number >= 0")
        variant = sample.get("variant")
        if allowed_variants:
            if not isinstance(variant, str) or variant not in allowed_variants:
                raise EvidenceError(
                    f"{sample_file.name}: variant must be one of {allowed_variants}"
                )
        else:
            if variant not in (None, ""):
                raise EvidenceError(
                    f"{sample_file.name}: unexpected variant {variant!r} "
                    "(scenario declares no variants)"
                )
            variant = None
        raw_name = sample.get("raw_log")
        raw_sha = sample.get("raw_log_sha256")
        if not isinstance(raw_name, str) or not raw_name.strip():
            raise EvidenceError(f"{sample_file.name}: raw_log is required")
        if not isinstance(raw_sha, str) or not SHA256_RE.match(raw_sha):
            raise EvidenceError(f"{sample_file.name}: raw_log_sha256 must be 64-hex")
        raw_path = _safe_relative(samples_dir, raw_name)
        if not raw_path.is_file():
            raise EvidenceError(f"{sample_file.name}: raw_log file missing: {raw_name}")
        actual_sha = sha256_file(raw_path)
        if actual_sha != raw_sha:
            raise EvidenceError(
                f"{sample_file.name}: raw_log sha256 mismatch "
                f"(recorded {raw_sha}, actual {actual_sha})"
            )
        rows.append(
            {
                "value": float(value),
                "variant": variant,
                "raw": {
                    "sample": sample_file.name,
                    "raw_log": raw_name,
                    "raw_log_sha256": actual_sha,
                },
            }
        )
    return rows


def _stats_payload(
    rows: list[dict[str, Any]],
    required: int,
    scenario_id: str,
    expected_metric: str,
    *,
    variant: str | None = None,
) -> dict[str, Any]:
    if len(rows) < required:
        label = f"{scenario_id} variant {variant}" if variant else scenario_id
        raise EvidenceError(
            f"[НП] {label}: only {len(rows)} valid sample(s), "
            f"Evidence Gate requires >= {required}"
        )
    values = sorted(row["value"] for row in rows)
    payload: dict[str, Any] = {
        "schema": 1,
        "particle": "P-42",
        "generated_at": _utc_now(),
        "scenario": scenario_id,
        "metric": expected_metric,
        "status": "[ИЗМ]",
        "count": len(values),
        "runs_required": required,
        "min_ms": _round(values[0]),
        "median_ms": _round(statistics.median(values)),
        "p90_ms": _round(percentile(values, 90)),
        "p95_ms": _round(percentile(values, 95)),
        "max_ms": _round(values[-1]),
        "spread_ms": _round(values[-1] - values[0]),
        "raw_logs": [row["raw"] for row in rows],
    }
    if variant is not None:
        payload["variant"] = variant
    return payload


def summarize_samples(
    samples_dir: Path,
    scenario_id: str,
    *,
    scenarios_doc: dict | None = None,
    metric: str | None = None,
    variant: str | None = None,
) -> dict[str, Any]:
    doc = scenarios_doc or load_scenarios(DEFAULT_SCENARIOS)
    scenario = scenario_by_id(doc, scenario_id)
    expected_metric = metric or scenario["metric"]
    samples_dir = Path(samples_dir)
    if not samples_dir.is_dir():
        raise EvidenceError(f"[НП] samples directory does not exist: {samples_dir}")
    variants = scenario_variants(scenario)
    rows = _read_samples(samples_dir, scenario_id, expected_metric, variants)
    required = scenario["min_runs"]
    if not variants:
        if variant is not None:
            raise EvidenceError(
                f"{scenario_id}: variant is not supported (scenario declares none)"
            )
        return _stats_payload(rows, required, scenario_id, expected_metric)
    if variant is not None:
        if variant not in variants:
            raise EvidenceError(
                f"{scenario_id}: unknown variant {variant!r}; expected one of {variants}"
            )
        selected = [row for row in rows if row["variant"] == variant]
        payload = _stats_payload(
            selected,
            required,
            scenario_id,
            expected_metric,
            variant=variant,
        )
        payload["variants_required"] = variants
        return payload
    per_variant: dict[str, dict[str, Any]] = {}
    total = 0
    for name in variants:
        selected = [row for row in rows if row["variant"] == name]
        stats = _stats_payload(
            selected,
            required,
            scenario_id,
            expected_metric,
            variant=name,
        )
        per_variant[name] = stats
        total += stats["count"]
    return {
        "schema": 1,
        "particle": "P-42",
        "generated_at": _utc_now(),
        "scenario": scenario_id,
        "metric": expected_metric,
        "status": "[ИЗМ]",
        "count": total,
        "runs_required_per_variant": required,
        "variants_required": variants,
        "variants": per_variant,
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _write_json(path: Path | None, payload: Any) -> None:
    text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    if path is None:
        sys.stdout.write(text)
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    sys.stdout.write(f"wrote {path}\n")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    scenarios = sub.add_parser("scenarios", help="validate and print S1-S7 scenarios")
    scenarios.add_argument("--config", type=Path, default=DEFAULT_SCENARIOS)
    scenarios.add_argument("--json", action="store_true")

    manifest = sub.add_parser("manifest", help="create a baseline manifest from git refs")
    manifest.add_argument("--root", type=Path, default=REPO_ROOT)
    manifest.add_argument("--base", required=True)
    manifest.add_argument("--candidate", required=True)
    manifest.add_argument("--base-branch")
    manifest.add_argument("--candidate-branch")
    manifest.add_argument("--device-json", type=Path)
    manifest.add_argument("--g2-sanctioned", action="store_true")
    manifest.add_argument("--g3-sanctioned", action="store_true")
    manifest.add_argument("--out", type=Path)

    verify = sub.add_parser("verify-manifest", help="validate a baseline manifest")
    verify.add_argument("path", type=Path)
    verify.add_argument("--config", type=Path, default=DEFAULT_SCENARIOS)

    inventory = sub.add_parser("inventory", help="static S7 asset/so inventory")
    inventory.add_argument("--root", type=Path, default=REPO_ROOT)
    inventory.add_argument("--out", type=Path)

    summarize = sub.add_parser("summarize", help="Evidence Gate stats over raw run samples")
    summarize.add_argument("--scenario", required=True, choices=SCENARIO_IDS)
    summarize.add_argument("--samples", type=Path, required=True)
    summarize.add_argument("--metric")
    summarize.add_argument("--variant")
    summarize.add_argument("--config", type=Path, default=DEFAULT_SCENARIOS)
    summarize.add_argument("--out", type=Path)

    run = sub.add_parser("run-scenario", help="print the plan or run it under a sanction")
    run.add_argument("scenario", choices=SCENARIO_IDS)
    run.add_argument("--config", type=Path, default=DEFAULT_SCENARIOS)
    run.add_argument("--execute", action="store_true")
    run.add_argument("--g2-sanctioned", action="store_true")
    run.add_argument("--g3-sanctioned", action="store_true")
    run.add_argument("--serial", default="")
    run.add_argument("--app-id", default="com.openminis.app.clone")
    run.add_argument("--component")
    run.add_argument("--rpc-port", default="5322")
    run.add_argument("--local-rpc-port", default="5322")
    run.add_argument("--runs", type=int, default=1)
    run.add_argument("--raw-log", type=Path)
    run.add_argument(
        "--interactive",
        action="store_true",
        help="wait for Enter after each manual_action before collecting logs",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.command == "scenarios":
            doc = load_scenarios(args.config)
            if args.json:
                _write_json(None, doc)
            else:
                for scenario in doc["scenarios"]:
                    plan = plan_scenario(doc, scenario["id"])
                    print(format_plan(plan))
                    print()
            return 0
        if args.command == "manifest":
            doc = load_scenarios(DEFAULT_SCENARIOS)
            device = None
            if args.device_json:
                try:
                    device = json.loads(args.device_json.read_text(encoding="utf-8"))
                except (OSError, json.JSONDecodeError) as exc:
                    raise EvidenceError(f"cannot read device json: {exc}") from exc
            payload = build_manifest(
                args.root,
                args.base,
                args.candidate,
                base_branch=args.base_branch,
                candidate_branch=args.candidate_branch,
                device=device,
                scenarios_doc=doc,
                g2_sanctioned=args.g2_sanctioned,
                g3_sanctioned=args.g3_sanctioned,
            )
            errors = validate_manifest(payload, doc)
            if errors:
                raise EvidenceError("manifest validation failed: " + "; ".join(errors))
            _write_json(args.out, payload)
            return 0
        if args.command == "verify-manifest":
            doc = load_scenarios(args.config)
            try:
                payload = json.loads(args.path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise EvidenceError(f"cannot read manifest {args.path}: {exc}") from exc
            errors = validate_manifest(payload, doc)
            if errors:
                for error in errors:
                    print(f"ERROR: {error}", file=sys.stderr)
                print(f"baseline manifest FAILED ({len(errors)} error(s))", file=sys.stderr)
                return 1
            print(f"baseline manifest OK: {args.path}")
            return 0
        if args.command == "inventory":
            payload = build_inventory(args.root)
            if args.out:
                _write_json(args.out, payload)
            else:
                _write_json(None, payload)
            return 0
        if args.command == "summarize":
            doc = load_scenarios(args.config)
            payload = summarize_samples(
                args.samples,
                args.scenario,
                scenarios_doc=doc,
                metric=args.metric,
                variant=args.variant,
            )
            _write_json(args.out, payload)
            return 0
        if args.command == "run-scenario":
            doc = load_scenarios(args.config)
            env = default_env(
                {
                    "SERIAL": args.serial,
                    "APP_ID": args.app_id,
                    "APP_COMPONENT": args.component,
                    "RPC_PORT": args.rpc_port,
                    "LOCAL_RPC_PORT": args.local_rpc_port,
                    "RAW_LOG": str(args.raw_log) if args.raw_log else "",
                }
            )
            result = run_scenario(
                doc,
                args.scenario,
                execute=args.execute,
                g2_sanctioned=args.g2_sanctioned,
                g3_sanctioned=args.g3_sanctioned,
                env=env,
                runs=args.runs,
                raw_log=args.raw_log,
                interactive=args.interactive,
            )
            if not result["executed"]:
                print(format_plan(result["plan"]))
            else:
                print(
                    f"executed {result['scenario']} × {result['runs']} "
                    f"({len(result['commands'])} command(s))"
                )
            return 0
        raise EvidenceError(f"unknown command {args.command}")
    except EvidenceError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
