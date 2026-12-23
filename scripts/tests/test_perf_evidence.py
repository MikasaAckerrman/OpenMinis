#!/usr/bin/env python3
"""[P-42] Regression tests for scripts/perf_evidence.py and config/perf/scenarios.json."""
import copy
import hashlib
import json
import re
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "perf_evidence.py"
SCENARIOS = REPO_ROOT / "config" / "perf" / "scenarios.json"
sys.path.insert(0, str(REPO_ROOT / "scripts"))

import perf_evidence as pe  # noqa: E402


def git(root: Path, *args: str) -> str:
    result = subprocess.run(
        ["git", "-C", str(root), *args],
        capture_output=True,
        text=True,
        check=True,
    )
    return result.stdout.strip()


def init_git_repo(root: Path) -> tuple[str, str]:
    git(root, "init", "-q")
    git(root, "config", "user.email", "p42@example.invalid")
    git(root, "config", "user.name", "P42 Test")
    (root / "fixture.txt").write_text("base\n", encoding="utf-8")
    git(root, "add", "fixture.txt")
    git(root, "commit", "-q", "-m", "base")
    base = git(root, "rev-parse", "HEAD")
    (root / "fixture.txt").write_text("candidate\n", encoding="utf-8")
    git(root, "add", "fixture.txt")
    git(root, "commit", "-q", "-m", "candidate")
    candidate = git(root, "rev-parse", "HEAD")
    return base, candidate


class TestScenariosConfig(unittest.TestCase):
    def test_scenarios_cover_s1_to_s7_with_runs_and_gates(self):
        doc = pe.load_scenarios(SCENARIOS)
        self.assertEqual([s["id"] for s in doc["scenarios"]], list(pe.SCENARIO_IDS))
        by_id = {s["id"]: s for s in doc["scenarios"]}
        expected_runs = {"S1": 10, "S2": 10, "S3": 5, "S4": 5, "S5": 10, "S6": 5, "S7": 1}
        for sid, runs in expected_runs.items():
            self.assertEqual(by_id[sid]["min_runs"], runs, sid)
        for sid in ("S1", "S2", "S3", "S4", "S5", "S6"):
            self.assertEqual(by_id[sid]["gate"], "G2")
        self.assertEqual(by_id["S7"]["gate"], "G3")
        self.assertIn("[НП]", by_id["S7"]["apk_status"])
        self.assertEqual(by_id["S5"]["fixture"].split()[0], "providers-200")
        self.assertEqual(by_id["S2"]["variants"], pe.S2_VARIANTS)
        for sid in ("S2", "S3", "S4", "S5"):
            self.assertEqual(by_id[sid]["wait_mode"], "manual", sid)
        self.assertEqual(by_id["S6"]["wait_mode"], "duration")
        self.assertEqual(by_id["S6"]["duration_s"], 600)
        self.assertNotIn("wait_mode", by_id["S1"])
        self.assertNotIn("wait_mode", by_id["S7"])
        plan_s2 = pe.plan_scenario(doc, "S2")
        self.assertEqual(plan_s2["runs_required"], 30)
        self.assertEqual(plan_s2["variants"], pe.S2_VARIANTS)

    def test_config_rejects_low_runs_and_invalid_wait_or_variants(self):
        base_doc = json.loads(SCENARIOS.read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "scenarios.json"

            def check(doc: dict, fragment: str) -> None:
                path.write_text(json.dumps(doc), encoding="utf-8")
                with self.assertRaises(pe.EvidenceError) as ctx:
                    pe.load_scenarios(path)
                self.assertIn(fragment, str(ctx.exception))

            doc = copy.deepcopy(base_doc)
            doc["scenarios"][1]["min_runs"] = 5
            check(doc, "min_runs must be >= 10")

            doc = copy.deepcopy(base_doc)
            doc["scenarios"][1]["variants"] = ["session-100"]
            check(doc, "variants must be")

            doc = copy.deepcopy(base_doc)
            doc["scenarios"][4]["manual_action"] = ""
            check(doc, "wait_mode manual requires manual_action")

            doc = copy.deepcopy(base_doc)
            doc["scenarios"][5]["duration_s"] = 500
            check(doc, "duration_s must be >= 600")

            doc = copy.deepcopy(base_doc)
            del doc["scenarios"][2]["wait_mode"]
            check(doc, "S3: wait_mode must be 'manual'")

    def test_config_contains_no_real_secret_shapes(self):
        text = SCENARIOS.read_text(encoding="utf-8")
        self.assertIsNone(re.search(r"sk-[A-Za-z0-9_-]{20,}", text))

    def test_plan_renders_placeholders_without_executing(self):
        doc = pe.load_scenarios(SCENARIOS)
        plan = pe.plan_scenario(doc, "S1", {"SERIAL": "SERIAL123"})
        rendered = json.dumps(plan)
        self.assertNotIn("${SERIAL}", rendered)
        self.assertIn("SERIAL123", rendered)
        self.assertIn("debug.logs.setEnabled", rendered)
        self.assertIn("P-42", doc["particle"])

    def test_render_argv_rejects_unknown_placeholder(self):
        with self.assertRaises(pe.EvidenceError):
            pe.render_argv(["adb", "${NOPE}"], {"SERIAL": "x"})


class TestManifest(unittest.TestCase):
    def test_build_manifest_captures_refs_diff_and_static_status(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base, candidate = init_git_repo(root)
            manifest = pe.build_manifest(
                root,
                base,
                candidate,
                base_branch="main",
                candidate_branch="main",
                scenarios_doc=doc,
            )
            self.assertEqual(manifest["base"]["commit"], base)
            self.assertEqual(manifest["candidate"]["commit"], candidate)
            self.assertEqual(manifest["merge_base"], base)
            self.assertEqual(manifest["gates"], {"G2": "not sanctioned", "G3": "not sanctioned"})
            self.assertGreater(manifest["diff_bytes"], 0)
            diff = subprocess.run(
                ["git", "-C", str(root), "diff", "--binary", base, candidate],
                capture_output=True,
                check=True,
            ).stdout
            self.assertEqual(manifest["diff_sha256"], hashlib.sha256(diff).hexdigest())
            self.assertTrue(manifest["device"]["status"].startswith("[НП]"))
            for sid in pe.SCENARIO_IDS:
                self.assertEqual(manifest["scenarios"][sid]["status"], "[НП]")
                self.assertEqual(manifest["scenarios"][sid]["runs"], 0)
            self.assertEqual(manifest["scenarios"]["S2"]["runs_required"], 30)
            self.assertEqual(manifest["scenarios"]["S2"]["min_runs_per_variant"], 10)
            self.assertEqual(manifest["scenarios"]["S2"]["variants"], pe.S2_VARIANTS)
            self.assertEqual(manifest["scenarios"]["S5"]["runs_required"], 10)
            self.assertEqual(pe.validate_manifest(manifest, doc), [])

    def test_device_metadata_requires_sanction_and_all_fields(self):
        doc = pe.load_scenarios(SCENARIOS)
        device = {
            "build_type": "clone-debug",
            "version_code": "1",
            "device_model": "test-device",
            "android_version": "15",
            "thermal_status": "nominal",
            "battery_pct": 90,
            "screen_state": "on",
        }
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base, candidate = init_git_repo(root)
            with self.assertRaises(pe.SanctionError):
                pe.build_manifest(
                    root,
                    base,
                    candidate,
                    base_branch="main",
                    candidate_branch="main",
                    device=device,
                    scenarios_doc=doc,
                )
            manifest = pe.build_manifest(
                root,
                base,
                candidate,
                base_branch="main",
                candidate_branch="main",
                device=device,
                scenarios_doc=doc,
                g2_sanctioned=True,
            )
            self.assertEqual(manifest["gates"]["G2"], "sanctioned")
            self.assertEqual(manifest["device"]["status"], "recorded")
            self.assertEqual(pe.validate_manifest(manifest, doc), [])

    def test_measured_status_requires_sanction_runs_and_raw_hashes(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base, candidate = init_git_repo(root)
            manifest = pe.build_manifest(
                root, base, candidate, base_branch="main", candidate_branch="main",
                scenarios_doc=doc,
            )
            manifest["scenarios"]["S1"].update(
                {
                    "status": "[ИЗМ]",
                    "runs": 10,
                    "raw_logs": [{"path": "raw.log", "sha256": "a" * 64}],
                }
            )
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("cannot be measured while device is [НП]" in e for e in errors))
            self.assertTrue(any("requires G2 sanctioned" in e for e in errors))

            manifest["device"] = {key: "x" for key in pe.DEVICE_KEYS}
            manifest["device"]["status"] = "recorded"
            manifest["gates"]["G2"] = "sanctioned"
            self.assertEqual(pe.validate_manifest(manifest, doc), [])

            manifest["scenarios"]["S2"].update(
                {
                    "status": "[ИЗМ]",
                    "runs": 30,
                    "raw_logs": [{"path": "s2.log", "sha256": "b" * 64}],
                }
            )
            self.assertEqual(pe.validate_manifest(manifest, doc), [])
            manifest["scenarios"]["S2"]["runs"] = 29
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("S2.runs must be >= 30" in e for e in errors))
            manifest["scenarios"]["S2"]["runs"] = 30
            manifest["scenarios"]["S2"]["variants"] = ["session-100"]
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("S2.variants must be" in e for e in errors))
            manifest["scenarios"]["S2"]["variants"] = pe.S2_VARIANTS

            manifest["scenarios"]["S1"]["runs"] = 9
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("runs must be >= 10" in e for e in errors))

            manifest["scenarios"]["S1"]["runs"] = 10
            manifest["scenarios"]["S1"]["raw_logs"] = []
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("requires raw_logs" in e for e in errors))

            manifest["scenarios"]["S1"]["raw_logs"] = [{"path": "raw.log", "sha256": "short"}]
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("sha256 must be 64-hex" in e for e in errors))

    def test_checked_in_baseline_manifest_matches_config_and_slice(self):
        doc = pe.load_scenarios(SCENARIOS)
        manifest_path = REPO_ROOT / "config" / "perf" / "baseline-manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertEqual(pe.validate_manifest(manifest, doc), [])
        expected = "e334c73e86d0781dee21b3c99bd8955716185d89"
        self.assertEqual(manifest["base"]["commit"], expected)
        self.assertEqual(manifest["candidate"]["commit"], expected)
        self.assertEqual(manifest["merge_base"], expected)
        self.assertEqual(manifest["diff_bytes"], 0)
        self.assertEqual(manifest["scenarios"]["S2"]["runs_required"], 30)
        self.assertEqual(manifest["scenarios"]["S2"]["min_runs_per_variant"], 10)
        self.assertEqual(manifest["scenarios"]["S5"]["runs_required"], 10)
        self.assertEqual(manifest["scenarios"]["S6"]["runs_required"], 5)

    def test_invalid_commit_and_branch_are_rejected(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base, candidate = init_git_repo(root)
            manifest = pe.build_manifest(
                root, base, candidate, base_branch="main", candidate_branch="main",
                scenarios_doc=doc,
            )
            manifest["base"]["commit"] = "not-a-sha"
            manifest["base"]["branch"] = "HEAD"
            errors = pe.validate_manifest(manifest, doc)
            self.assertTrue(any("40-hex commit SHA" in e for e in errors))
            self.assertTrue(any("explicit branch name" in e for e in errors))


class TestInventory(unittest.TestCase):
    def test_inventory_uses_tracked_files_and_reports_groups(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            git(root, "init", "-q")
            assets = root / "src/android/app/src/main/assets"
            jni = root / "src/android/app/src/main/jniLibs"
            (assets / "jieba").mkdir(parents=True)
            (assets / "jieba" / "dict.utf8").write_bytes(b"dict-bytes")
            (assets / "model.json").write_bytes(b"{}")
            (jni / "arm64-v8a").mkdir(parents=True)
            (jni / "arm64-v8a" / "librg.so").write_bytes(b"\x7fELF")
            git(root, "add", "src/android/app/src/main/assets")
            git(root, "add", "src/android/app/src/main/jniLibs")
            (assets / "untracked.tmp").write_bytes(b"ignored")
            payload = pe.build_inventory(root)
            self.assertTrue(payload["tracked_only"])
            paths = [entry["path"] for entry in payload["entries"]]
            self.assertEqual(
                paths,
                [
                    "src/android/app/src/main/assets/jieba/dict.utf8",
                    "src/android/app/src/main/assets/model.json",
                    "src/android/app/src/main/jniLibs/arm64-v8a/librg.so",
                ],
            )
            self.assertEqual(payload["totals"], {"files": 3, "bytes": 16})
            self.assertEqual(len(payload["groups"]), 2)
            assets_group = payload["groups"][0]
            self.assertEqual(assets_group["files"], 2)
            self.assertEqual(len(assets_group["digest_sha256"]), 64)
            self.assertEqual(payload["apk_inventory"]["status"], "[НП]")


class TestSummarize(unittest.TestCase):
    def write_samples(
        self,
        folder: Path,
        scenario: str,
        metric: str,
        values: list[float],
        *,
        variant: str | None = None,
        start_index: int = 0,
        bad_sha: bool = False,
    ) -> None:
        folder.mkdir(parents=True, exist_ok=True)
        for pos, value in enumerate(values):
            number = start_index + pos + 1
            raw = folder / f"run-{number:02d}.log"
            raw.write_text(f"raw-sample-{number}\n", encoding="utf-8")
            sha = hashlib.sha256(raw.read_bytes()).hexdigest()
            if bad_sha and pos == 0:
                sha = "0" * 64
            sample = {
                "scenario": scenario,
                "metric": metric,
                "value_ms": value,
                "raw_log": raw.name,
                "raw_log_sha256": sha,
            }
            if variant is not None:
                sample["variant"] = variant
            (folder / f"run-{number:02d}.json").write_text(
                json.dumps(sample), encoding="utf-8"
            )

    def test_s1_stats_are_computed_and_raw_hashes_verified(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            values = [float(v) for v in range(100, 1100, 100)]
            self.write_samples(folder, "S1", "coldStartFirstFrameMs", values)
            result = pe.summarize_samples(folder, "S1", scenarios_doc=doc)
            self.assertEqual(result["status"], "[ИЗМ]")
            self.assertEqual(result["count"], 10)
            self.assertEqual(result["min_ms"], 100.0)
            self.assertEqual(result["median_ms"], 550.0)
            self.assertEqual(result["p90_ms"], 910.0)
            self.assertEqual(result["p95_ms"], 955.0)
            self.assertEqual(result["max_ms"], 1000.0)
            self.assertEqual(result["spread_ms"], 900.0)
            self.assertEqual(len(result["raw_logs"]), 10)

    def test_s3_five_samples_and_p95_interpolates(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.write_samples(
                folder, "S3", "scrollJankFrames", [10.0, 20.0, 30.0, 40.0, 50.0]
            )
            result = pe.summarize_samples(folder, "S3", scenarios_doc=doc)
            self.assertEqual(result["count"], 5)
            self.assertEqual(result["median_ms"], 30.0)
            self.assertEqual(result["p90_ms"], 46.0)
            self.assertEqual(result["p95_ms"], 48.0)

    def test_s2_requires_ten_samples_per_variant_and_summarizes_each(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [float(10 * (i + 1)) for i in range(10)],
                variant="session-100",
                start_index=0,
            )
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [float(20 * (i + 1)) for i in range(10)],
                variant="session-400",
                start_index=10,
            )
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [float(30 * (i + 1)) for i in range(10)],
                variant="session-1000",
                start_index=20,
            )
            result = pe.summarize_samples(folder, "S2", scenarios_doc=doc)
            self.assertEqual(result["status"], "[ИЗМ]")
            self.assertEqual(result["count"], 30)
            self.assertEqual(result["runs_required_per_variant"], 10)
            self.assertEqual(result["variants_required"], pe.S2_VARIANTS)
            self.assertEqual(list(result["variants"]), pe.S2_VARIANTS)
            small = result["variants"]["session-100"]
            self.assertEqual(small["count"], 10)
            self.assertEqual(small["median_ms"], 55.0)
            self.assertEqual(small["p90_ms"], 91.0)
            self.assertEqual(small["p95_ms"], 95.5)
            self.assertEqual(result["variants"]["session-400"]["median_ms"], 110.0)

            only = pe.summarize_samples(
                folder, "S2", scenarios_doc=doc, variant="session-400"
            )
            self.assertEqual(only["variant"], "session-400")
            self.assertEqual(only["count"], 10)
            self.assertEqual(only["variants_required"], pe.S2_VARIANTS)

    def test_s2_rejects_insufficient_or_unlabelled_variants(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [10.0] * 9,
                variant="session-100",
                start_index=0,
            )
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [10.0] * 10,
                variant="session-400",
                start_index=9,
            )
            self.write_samples(
                folder,
                "S2",
                "tapToFirstFrameMs",
                [10.0] * 10,
                variant="session-1000",
                start_index=19,
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder, "S2", scenarios_doc=doc)
            self.assertIn("variant session-100", str(ctx.exception))
            self.assertIn("requires >= 10", str(ctx.exception))
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(
                    folder, "S2", scenarios_doc=doc, variant="session-100"
                )
            self.assertIn("variant session-100", str(ctx.exception))

            missing = Path(tmp) / "missing"
            self.write_samples(
                missing, "S2", "tapToFirstFrameMs", [10.0] * 10, start_index=0
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(missing, "S2", scenarios_doc=doc)
            self.assertIn("variant must be one of", str(ctx.exception))

            unknown = Path(tmp) / "unknown"
            self.write_samples(
                unknown,
                "S2",
                "tapToFirstFrameMs",
                [10.0] * 10,
                variant="session-50",
                start_index=0,
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(unknown, "S2", scenarios_doc=doc)
            self.assertIn("variant must be one of", str(ctx.exception))

            s1 = Path(tmp) / "s1"
            self.write_samples(
                s1,
                "S1",
                "coldStartFirstFrameMs",
                [100.0] * 10,
                variant="session-100",
                start_index=0,
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(s1, "S1", scenarios_doc=doc)
            self.assertIn("unexpected variant", str(ctx.exception))

    def test_missing_or_insufficient_samples_are_not_measured(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder, "S1", scenarios_doc=doc)
            self.assertIn("[НП]", str(ctx.exception))
            self.write_samples(
                folder, "S1", "coldStartFirstFrameMs", [10.0] * 9
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder, "S1", scenarios_doc=doc)
            self.assertIn("requires >= 10", str(ctx.exception))

    def test_raw_log_hash_mismatch_is_rejected(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.write_samples(
                folder,
                "S1",
                "coldStartFirstFrameMs",
                [100.0] * 10,
                bad_sha=True,
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder, "S1", scenarios_doc=doc)
            self.assertIn("sha256 mismatch", str(ctx.exception))

    def test_path_traversal_and_metric_mismatch_are_rejected(self):
        doc = pe.load_scenarios(SCENARIOS)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.write_samples(folder, "S1", "coldStartFirstFrameMs", [100.0] * 10)
            sample_file = folder / "run-01.json"
            sample = json.loads(sample_file.read_text(encoding="utf-8"))
            sample["raw_log"] = "../escape.log"
            sample_file.write_text(json.dumps(sample), encoding="utf-8")
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder, "S1", scenarios_doc=doc)
            self.assertIn("relative to the sample dir", str(ctx.exception))

            self.write_samples(
                folder / "s2",
                "S2",
                "tapToFirstFrameMs",
                [10.0] * 10,
                variant="session-100",
            )
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.summarize_samples(folder / "s2", "S2", scenarios_doc=doc, metric="wrong")
            self.assertIn("metric", str(ctx.exception))


class TestRunScenario(unittest.TestCase):
    def harmless_doc(self) -> dict:
        doc = copy.deepcopy(pe.load_scenarios(SCENARIOS))
        for scenario in doc["scenarios"][:6]:
            scenario["commands"] = {
                "prepare": [["python3", "-c", "print('prepare-ok')"]],
                "per_run": [["python3", "-c", "print('per-run-ok')"]],
                "collect": [["python3", "-c", "print('collect-ok')"]],
                "cleanup": [["python3", "-c", "print('cleanup-ok')"]],
            }
        return doc

    def test_execute_refuses_without_gate_sanction(self):
        doc = pe.load_scenarios(SCENARIOS)
        env = pe.default_env({"SERIAL": "SERIAL123"})
        with self.assertRaises(pe.SanctionError):
            pe.run_scenario(doc, "S1", execute=True, env=env)
        with self.assertRaises(pe.SanctionError):
            pe.run_scenario(doc, "S7", execute=True)

    def test_plan_mode_never_executes(self):
        doc = pe.load_scenarios(SCENARIOS)
        result = pe.run_scenario(doc, "S2", execute=False)
        self.assertFalse(result["executed"])
        self.assertIn("prepare", result["plan"]["commands"])
        self.assertIn("adb", result["plan"]["commands"]["prepare"][0][0])

    def test_sanctioned_harmless_command_executes_and_writes_raw_log(self):
        doc = copy.deepcopy(pe.load_scenarios(SCENARIOS))
        doc["scenarios"][0]["commands"] = {
            "prepare": [["python3", "-c", "print('prepare-ok')"]],
            "per_run": [["python3", "-c", "print('run-ok')"]],
            "collect": [],
            "cleanup": [],
        }
        env = pe.default_env({"SERIAL": "SERIAL123"})
        with tempfile.TemporaryDirectory() as tmp:
            raw_log = Path(tmp) / "raw.log"
            result = pe.run_scenario(
                doc,
                "S1",
                execute=True,
                g2_sanctioned=True,
                env=env,
                runs=10,
                raw_log=raw_log,
            )
            self.assertTrue(result["executed"])
            self.assertEqual(result["runs"], 10)
            self.assertEqual(len(result["commands"]), 11)
            self.assertTrue(raw_log.is_file())
            text = raw_log.read_text(encoding="utf-8")
            self.assertIn("prepare-ok", text)
            self.assertIn("run-ok", (raw_log.parent / "raw.run01.log").read_text(encoding="utf-8"))

    def test_manual_scenario_requires_interactive_and_prompts_between_per_run_and_collect(self):
        doc = self.harmless_doc()
        env = pe.default_env({"SERIAL": "SERIAL123"})
        with tempfile.TemporaryDirectory() as tmp:
            raw_log = Path(tmp) / "raw.log"
            with self.assertRaises(pe.EvidenceError) as ctx:
                pe.run_scenario(
                    doc,
                    "S2",
                    execute=True,
                    g2_sanctioned=True,
                    env=env,
                    runs=30,
                    raw_log=raw_log,
                )
            self.assertIn("--interactive", str(ctx.exception))
            self.assertFalse(raw_log.exists())

            prompts: list[str] = []

            def fake_input(prompt: str) -> str:
                prompts.append(prompt)
                return ""

            result = pe.run_scenario(
                doc,
                "S2",
                execute=True,
                g2_sanctioned=True,
                env=env,
                runs=30,
                raw_log=raw_log,
                interactive=True,
                prompt_input=fake_input,
            )
            self.assertEqual(len(prompts), 30)
            self.assertIn("run 1/30", prompts[0])
            self.assertIn("variant=session-100", prompts[0])
            self.assertIn("variant=session-400", prompts[10])
            self.assertIn("variant=session-1000", prompts[20])
            phases = [
                (entry["phase"], entry.get("mode")) for entry in result["commands"]
            ]
            expected = (
                [("prepare", None)]
                + [("per_run", None), ("wait", "manual"), ("collect", None)] * 30
                + [("cleanup", None)]
            )
            self.assertEqual(phases, expected)
            waits = [entry for entry in result["commands"] if entry["phase"] == "wait"]
            self.assertEqual([w["run"] for w in waits], list(range(1, 31)))
            self.assertEqual(
                [w["variant"] for w in waits],
                ["session-100"] * 10 + ["session-400"] * 10 + ["session-1000"] * 10,
            )
            run01 = (Path(tmp) / "raw.run01.log").read_text(encoding="utf-8")
            self.assertLess(
                run01.index("per-run-ok"), run01.index("manual action confirmed")
            )
            self.assertLess(
                run01.index("manual action confirmed"), run01.index("collect-ok")
            )
            self.assertIn("variant=session-100", run01)

    def test_manual_wait_aborts_when_stdin_is_closed(self):
        doc = self.harmless_doc()
        env = pe.default_env({"SERIAL": "SERIAL123"})

        def closed(_prompt: str) -> str:
            raise EOFError

        with self.assertRaises(pe.EvidenceError) as ctx:
            pe.run_scenario(
                doc,
                "S2",
                execute=True,
                g2_sanctioned=True,
                env=env,
                runs=30,
                interactive=True,
                prompt_input=closed,
            )
        self.assertIn("stdin closed", str(ctx.exception))

    def test_s6_duration_wait_sleeps_600s_per_run_between_per_run_and_collect(self):
        doc = self.harmless_doc()
        env = pe.default_env({"SERIAL": "SERIAL123"})
        sleeps: list[float] = []
        result = pe.run_scenario(
            doc,
            "S6",
            execute=True,
            g2_sanctioned=True,
            env=env,
            runs=5,
            sleep_fn=sleeps.append,
        )
        self.assertEqual(sleeps, [600.0] * 5)
        phases = [entry["phase"] for entry in result["commands"]]
        self.assertEqual(
            phases, ["prepare"] + ["per_run", "wait", "collect"] * 5 + ["cleanup"]
        )
        waits = [entry for entry in result["commands"] if entry["phase"] == "wait"]
        self.assertEqual([w["duration_s"] for w in waits], [600.0] * 5)
        self.assertTrue(all(w["mode"] == "duration" for w in waits))

    def test_s6_duration_wait_uses_real_sleep_by_default(self):
        doc = self.harmless_doc()
        doc["scenarios"][5]["duration_s"] = 0.05
        env = pe.default_env({"SERIAL": "SERIAL123"})
        start = time.monotonic()
        result = pe.run_scenario(
            doc,
            "S6",
            execute=True,
            g2_sanctioned=True,
            env=env,
            runs=5,
        )
        elapsed = time.monotonic() - start
        self.assertTrue(result["executed"])
        self.assertGreaterEqual(elapsed, 0.2)

    def test_s7_static_executes_only_with_g3_sanction(self):
        doc = copy.deepcopy(pe.load_scenarios(SCENARIOS))
        doc["scenarios"][-1]["commands"]["static"] = [
            ["python3", "-c", "print('static-ok')"]
        ]
        result = pe.run_scenario(doc, "S7", execute=True, g3_sanctioned=True)
        self.assertTrue(result["executed"])
        self.assertEqual(result["commands"][0]["phase"], "static")
        self.assertEqual(result["commands"][0]["exit_code"], 0)

    def test_g2_execution_requires_serial_and_min_runs(self):
        doc = pe.load_scenarios(SCENARIOS)
        with self.assertRaises(pe.EvidenceError):
            pe.run_scenario(
                doc,
                "S1",
                execute=True,
                g2_sanctioned=True,
                env=pe.default_env({"SERIAL": ""}),
                runs=10,
            )
        with self.assertRaises(pe.EvidenceError):
            pe.run_scenario(
                doc,
                "S1",
                execute=True,
                g2_sanctioned=True,
                env=pe.default_env({"SERIAL": "SERIAL123"}),
                runs=2,
            )
        with self.assertRaises(pe.EvidenceError) as ctx:
            pe.run_scenario(
                doc,
                "S2",
                execute=True,
                g2_sanctioned=True,
                env=pe.default_env({"SERIAL": "SERIAL123"}),
                runs=10,
                interactive=True,
            )
        self.assertIn("minimum 30", str(ctx.exception))


class TestCli(unittest.TestCase):
    def test_cli_manual_execution_requires_interactive_and_parses_flags(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc = json.loads(SCENARIOS.read_text(encoding="utf-8"))
            doc["scenarios"][1]["commands"] = {
                "prepare": [["python3", "-c", "print('prepare-ok')"]],
                "per_run": [["python3", "-c", "print('per-run-ok')"]],
                "collect": [["python3", "-c", "print('collect-ok')"]],
                "cleanup": [["python3", "-c", "print('cleanup-ok')"]],
            }
            config = Path(tmp) / "scenarios.json"
            config.write_text(json.dumps(doc), encoding="utf-8")
            result = subprocess.run(
                [
                    sys.executable,
                    str(SCRIPT),
                    "run-scenario",
                    "S2",
                    "--config",
                    str(config),
                    "--execute",
                    "--g2-sanctioned",
                    "--serial",
                    "SERIAL123",
                    "--runs",
                    "30",
                ],
                capture_output=True,
                text=True,
                cwd=str(REPO_ROOT),
            )
            self.assertEqual(result.returncode, 2)
            self.assertIn("--interactive", result.stderr)
        parser = pe.build_parser()
        args = parser.parse_args(
            [
                "run-scenario",
                "S2",
                "--execute",
                "--g2-sanctioned",
                "--serial",
                "SERIAL123",
                "--runs",
                "30",
                "--interactive",
            ]
        )
        self.assertTrue(args.interactive)
        args = parser.parse_args(
            ["summarize", "--scenario", "S2", "--samples", "x", "--variant", "session-100"]
        )
        self.assertEqual(args.variant, "session-100")

    def test_scenarios_cli_and_invalid_manifest_cli(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "scenarios"],
            capture_output=True,
            text=True,
            cwd=str(REPO_ROOT),
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("S7 —", result.stdout)
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "bad.json"
            bad.write_text(json.dumps({"schema": 1}), encoding="utf-8")
            verify = subprocess.run(
                [sys.executable, str(SCRIPT), "verify-manifest", str(bad)],
                capture_output=True,
                text=True,
                cwd=str(REPO_ROOT),
            )
            self.assertEqual(verify.returncode, 1)
            self.assertIn("baseline manifest FAILED", verify.stderr)


if __name__ == "__main__":
    unittest.main()
