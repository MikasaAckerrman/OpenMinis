#!/usr/bin/env python3
"""[P-03] Regression tests for scripts/check_architecture.py.

Every rule has a positive fixture (passes) and an artificial violation (fails).
Changed-closure and scoped-baseline-update behavior are covered with a real
temporary git repository.
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_architecture.py"
PACKAGE_ROOT = "com.openminis.app"


def write_policy(tmp: Path, limit: int = 20) -> Path:
    policy = {
        "schema": 1,
        "package_root": PACKAGE_ROOT,
        "exception_expires": "2030-01-01",
        "layers": [
            {"name": "common", "rank": 0, "packages": ["common"]},
            {"name": "data", "rank": 1, "packages": ["data"]},
            {"name": "core", "rank": 2, "packages": ["core", "agent", "tools"]},
            {"name": "entry", "rank": 3, "packages": ["", "ui"]},
        ],
        "rules": {
            "unmanaged-package": True,
            "layer-direction": True,
            "deep-import": {"max_cross_domain_subpackage_depth": 1},
            "cycles": True,
            "max-file-lines": {"limit": limit},
        },
        "ignore_imports": [
            "com.openminis.app.R",
            "com.openminis.app.BuildConfig",
        ],
    }
    path = tmp / "policy.json"
    path.write_text(json.dumps(policy, indent=2) + "\n", encoding="utf-8")
    return path


def add_file(root: Path, rel: str, content: str) -> Path:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    return path


def make_clean_fixture(tmp: Path):
    root = tmp / "src"
    add_file(root, "com/openminis/app/common/Common.kt",
             "package com.openminis.app.common\nclass Common\n")
    add_file(root, "com/openminis/app/data/Data.kt",
             "package com.openminis.app.data\n"
             "import com.openminis.app.common.Common\n"
             "class Data(val common: Common? = null)\n")
    add_file(root, "com/openminis/app/core/Core.kt",
             "package com.openminis.app.core\n"
             "import com.openminis.app.data.Data\n"
             "class Core(val data: Data? = null)\n")
    add_file(root, "com/openminis/app/ui/Ui.kt",
             "package com.openminis.app.ui\n"
             "import com.openminis.app.core.Core\n"
             "class Ui(val core: Core? = null)\n")
    add_file(root, "com/openminis/app/Main.kt",
             "package com.openminis.app\n"
             "import com.openminis.app.ui.Ui\n"
             "class Main(val ui: Ui? = null)\n")
    return root, write_policy(tmp), tmp / "baseline.json"


class TestArchitectureGate(unittest.TestCase):
    def run_arch(self, root, policy, *args):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(root),
             "--policy", str(policy), *map(str, args)],
            capture_output=True,
            text=True,
        )
        report = None
        if result.stdout.strip().startswith("{"):
            report = json.loads(result.stdout)
        return result, report

    def test_clean_fixture_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            write, write_report = self.run_arch(
                root, policy, "--write-baseline", baseline, "--json"
            )
            self.assertEqual(write.returncode, 0, write.stderr)
            self.assertEqual(write_report["files_scanned"], 5)
            self.assertEqual(write_report["baseline_exceptions"], 0)

            passed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(passed.returncode, 0, passed.stderr)
            self.assertEqual(report["status"], "ok")
            self.assertEqual(report["violations"], [])
            self.assertEqual(report["cycles"], [])
            self.assertEqual(report["unresolved_internal_imports"], [])
            self.assertEqual(report["fallback_imports"], [])

    def test_layer_direction_violation_fails_then_recovers(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            bad = add_file(
                root, "com/openminis/app/common/BadCommon.kt",
                "package com.openminis.app.common\n"
                "import com.openminis.app.core.Core\n"
                "class BadCommon(val core: Core? = null)\n",
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            rules = [v["rule"] for v in report["violations"]]
            self.assertIn("layer-direction", rules)
            self.assertEqual(report["status"], "failed")

            bad.unlink()
            recovered, _ = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(recovered.returncode, 0, recovered.stderr)

    def test_deep_import_violation_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            add_file(
                root, "com/openminis/app/core/internal/deep/Deep.kt",
                "package com.openminis.app.core.internal.deep\nclass Deep\n",
            )
            add_file(
                root, "com/openminis/app/ui/DeepUser.kt",
                "package com.openminis.app.ui\n"
                "import com.openminis.app.core.internal.deep.Deep\n"
                "class DeepUser(val deep: Deep? = null)\n",
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            rules = [v["rule"] for v in report["violations"]]
            self.assertIn("deep-import", rules)
            self.assertNotIn("layer-direction", rules)

    def test_new_cycle_fails_even_when_another_cycle_is_baselined(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            first_a = add_file(
                root, "com/openminis/app/core/CycleA.kt",
                "package com.openminis.app.core\n"
                "import com.openminis.app.agent.CycleB\n"
                "class CycleA(val cycleB: CycleB? = null)\n",
            )
            first_b = add_file(
                root, "com/openminis/app/agent/CycleB.kt",
                "package com.openminis.app.agent\n"
                "import com.openminis.app.core.CycleA\n"
                "class CycleB(val cycleA: CycleA? = null)\n",
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            self.assertIn("cycles", [v["rule"] for v in report["violations"]])

            # Accept the first cycle into the fixture baseline, then add a second.
            write, _ = self.run_arch(
                root, policy, "--write-baseline", baseline, "--json"
            )
            self.assertEqual(write.returncode, 0, write.stderr)
            passed, _ = self.run_arch(root, policy, "--baseline", baseline, "--json")
            self.assertEqual(passed.returncode, 0, passed.stderr)

            add_file(
                root, "com/openminis/app/core/CycleC.kt",
                "package com.openminis.app.core\n"
                "import com.openminis.app.tools.CycleD\n"
                "class CycleC(val cycleD: CycleD? = null)\n",
            )
            add_file(
                root, "com/openminis/app/tools/CycleD.kt",
                "package com.openminis.app.tools\n"
                "import com.openminis.app.core.CycleC\n"
                "class CycleD(val cycleC: CycleC? = null)\n",
            )
            second, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(second.returncode, 1)
            cycle_violations = [v for v in report["violations"] if v["rule"] == "cycles"]
            self.assertEqual(len(cycle_violations), 1)
            self.assertIn("com/openminis/app/core/CycleC.kt", cycle_violations[0]["paths"])
            self.assertIn("com/openminis/app/tools/CycleD.kt", cycle_violations[0]["paths"])

            (root / "com/openminis/app/core/CycleC.kt").unlink()
            (root / "com/openminis/app/tools/CycleD.kt").unlink()
            recovered, _ = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(recovered.returncode, 0, recovered.stderr)

    def test_new_oversized_file_fails_and_ledger_ceiling_catches_growth(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            content_20 = (
                "package com.openminis.app.core\n"
                + "\n".join(f"// line {i}" for i in range(1, 20))
                + "\n"
            )
            large = add_file(
                root, "com/openminis/app/core/Large.kt", content_20 + "// 21\n"
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            rules = [v["rule"] for v in report["violations"]]
            self.assertIn("max-file-lines", rules)

            # Freeze it into the baseline, then grow it: growth must fail.
            write, _ = self.run_arch(
                root, policy, "--write-baseline", baseline, "--json"
            )
            self.assertEqual(write.returncode, 0, write.stderr)
            passed, _ = self.run_arch(root, policy, "--baseline", baseline, "--json")
            self.assertEqual(passed.returncode, 0, passed.stderr)

            large.write_text(content_20 + "// 21\n// 22\n", encoding="utf-8")
            grew, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(grew.returncode, 1)
            self.assertIn("max-file-lines", [v["rule"] for v in report["violations"]])

            large.write_text(content_20, encoding="utf-8")
            shrank, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(shrank.returncode, 0, shrank.stderr)
            self.assertGreaterEqual(report["unused_exceptions"], 1)

    def test_unmanaged_package_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            add_file(
                root, "com/openminis/app/other/Other.kt",
                "package com.openminis.app.other\nclass Other\n",
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            self.assertIn("unmanaged-package", [v["rule"] for v in report["violations"]])

    def test_expired_exception_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            baseline.write_text(json.dumps({
                "schema": 1,
                "exceptions": [{
                    "id": "ARCH-CYCLE-001",
                    "rule": "cycles",
                    "paths": ["a.kt", "b.kt"],
                    "reason": "expired fixture",
                    "expires": "2000-01-01",
                }],
            }), encoding="utf-8")
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            self.assertTrue(any("expired" in e for e in report["schema_errors"]))

    def test_missing_or_null_expires_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            for name, extra in (("missing", {}), ("null", {"expires": None})):
                exc = {
                    "id": "ARCH-CYCLE-001",
                    "rule": "cycles",
                    "paths": ["a.kt", "b.kt"],
                    "reason": "fixture without valid expiry",
                    **extra,
                }
                baseline.write_text(
                    json.dumps({"schema": 1, "exceptions": [exc]}), encoding="utf-8"
                )
                failed, report = self.run_arch(
                    root, policy, "--baseline", baseline, "--json"
                )
                self.assertEqual(failed.returncode, 1, name)
                self.assertTrue(
                    any("expires is required" in e for e in report["schema_errors"]),
                    name,
                )

    def test_unresolved_internal_import_fails_then_recovers(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root, policy, baseline = make_clean_fixture(tmp_path)
            self.assertEqual(
                self.run_arch(root, policy, "--write-baseline", baseline)[0].returncode, 0
            )
            bad = add_file(
                root, "com/openminis/app/ui/BadImport.kt",
                "package com.openminis.app.ui\n"
                "import com.openminis.app.missing.Missing\n"
                "class BadImport(val missing: Missing? = null)\n",
            )
            failed, report = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(failed.returncode, 1)
            self.assertEqual(report["status"], "failed")
            self.assertIn("unresolved-import", [v["rule"] for v in report["violations"]])
            self.assertEqual(len(report["unresolved_internal_imports"]), 1)
            self.assertEqual(report["fallback_imports"], [])

            bad.unlink()
            recovered, _ = self.run_arch(
                root, policy, "--baseline", baseline, "--json"
            )
            self.assertEqual(recovered.returncode, 0, recovered.stderr)

    def test_changed_closure_and_scoped_baseline_update(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            repo = tmp_path / "repo"
            root = repo / "src"
            policy = write_policy(tmp_path)
            add_file(root, "com/openminis/app/core/A.kt",
                     "package com.openminis.app.core\nclass A\n")
            add_file(root, "com/openminis/app/agent/B.kt",
                     "package com.openminis.app.agent\n"
                     "import com.openminis.app.core.A\n"
                     "class B(val a: A? = null)\n")
            add_file(root, "com/openminis/app/tools/C.kt",
                     "package com.openminis.app.tools\n"
                     "import com.openminis.app.agent.B\n"
                     "class C(val b: B? = null)\n")
            add_file(root, "com/openminis/app/core/X.kt",
                     "package com.openminis.app.core\nclass X\n")

            for command in (
                ["git", "init", "-q"],
                ["git", "config", "user.email", "test@example.com"],
                ["git", "config", "user.name", "test"],
                ["git", "add", "src"],
                ["git", "commit", "-q", "-m", "fixture base"],
            ):
                result = subprocess.run(command, cwd=repo, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)

            target = root / "com/openminis/app/core/A.kt"
            target.write_text(
                "package com.openminis.app.core\n// changed\nclass A\n", encoding="utf-8"
            )
            baseline = tmp_path / "baseline.json"
            report_result, report = self.run_arch(
                root, policy, "--changed-from", "HEAD", "--json"
            )
            self.assertEqual(report_result.returncode, 0, report_result.stderr)
            self.assertEqual(
                report["changed"]["changed_files"],
                ["com/openminis/app/core/A.kt"],
            )
            self.assertEqual(
                report["changed"]["closure"],
                [
                    "com/openminis/app/agent/B.kt",
                    "com/openminis/app/core/A.kt",
                    "com/openminis/app/tools/C.kt",
                ],
            )
            self.assertNotIn("com/openminis/app/core/X.kt", report["changed"]["closure"])

            baseline.write_text(json.dumps({
                "schema": 1,
                "created_at": "2026-12-16",
                "reason": "scoped update fixture",
                "exceptions": [
                    {
                        "id": "ARCH-LAYER-099",
                        "rule": "layer-direction",
                        "paths": ["com/openminis/app/core/X.kt"],
                        "reason": "outside closure preserve me",
                        "expires": "2030-01-01",
                        "max_count": 2,
                    },
                    {
                        "id": "ARCH-LAYER-098",
                        "rule": "layer-direction",
                        "paths": ["com/openminis/app/core/A.kt"],
                        "reason": "inside closure drop me",
                        "expires": "2030-01-01",
                        "max_count": 2,
                    },
                ],
            }), encoding="utf-8")
            scoped, _ = self.run_arch(
                root, policy,
                "--write-baseline", baseline,
                "--changed-from", "HEAD",
                "--json",
            )
            self.assertEqual(scoped.returncode, 0, scoped.stderr)
            updated = json.loads(baseline.read_text(encoding="utf-8"))
            self.assertEqual(len(updated["exceptions"]), 1)
            preserved = updated["exceptions"][0]
            self.assertEqual(preserved["id"], "ARCH-LAYER-099")
            self.assertEqual(preserved["paths"], ["com/openminis/app/core/X.kt"])
            self.assertEqual(preserved["reason"], "outside closure preserve me")
            self.assertEqual(preserved["max_count"], 2)
            self.assertIn("scoped_update", updated)


if __name__ == "__main__":
    unittest.main()
