#!/usr/bin/env python3
"""[P-04] Regression tests for scripts/check_room_schema_ratchet.py.

Covers: clean fixture passes; additive version bump passes; deleting a column
or table fails; incompatible affinity/nullability change fails; adding a
column in-place without a version bump fails; non-contiguous versions fail.
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_room_schema_ratchet.py"
DB_NAME = "com.example.TestDatabase"


def entity(table: str, columns: list) -> dict:
    fields = []
    primary = None
    for name, affinity, not_null, is_pk in columns:
        fields.append({
            "fieldPath": name,
            "columnName": name,
            "affinity": affinity,
            "notNull": not_null,
        })
        if is_pk:
            primary = name
    return {
        "tableName": table,
        "fields": fields,
        "primaryKey": {"autoGenerate": False, "columnNames": [primary or columns[0][0]]},
    }


def write_version(root: Path, version: int, entities: list, db_name: str = DB_NAME) -> None:
    directory = root / db_name
    directory.mkdir(parents=True, exist_ok=True)
    doc = {
        "formatVersion": 1,
        "database": {
            "version": version,
            "identityHash": f"hash-{version}",
            "entities": entities,
            "views": [],
            "setupQueries": [],
        },
    }
    (directory / f"{version}.json").write_text(
        json.dumps(doc, indent=2) + "\n", encoding="utf-8"
    )


BASE_COLUMNS = [
    ("id", "TEXT", True, True),
    ("title", "TEXT", False, False),
    ("body", "TEXT", True, False),
]


class TestRoomSchemaRatchet(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def make_fixture(self, tmp: Path):
        schemas = tmp / "schemas"
        write_version(schemas, 1, [entity("notes", BASE_COLUMNS)])
        baseline = tmp / "baseline.json"
        written = self.run_script(
            "--schemas", schemas, "--write-baseline", baseline
        )
        self.assertEqual(written.returncode, 0, written.stderr)
        return schemas, baseline

    def test_clean_fixture_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            schemas, baseline = self.make_fixture(Path(tmp))
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            report = json.loads(result.stdout)
            self.assertEqual(report["status"], "ok")
            self.assertEqual(report["databases"][DB_NAME]["version"], 1)

    def test_additive_version_bump_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            schemas, baseline = self.make_fixture(tmp_path)
            added_columns = BASE_COLUMNS + [("created_at", "INTEGER", True, False)]
            write_version(schemas, 2, [entity("notes", added_columns)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            report = json.loads(result.stdout)
            self.assertEqual(report["databases"][DB_NAME]["version"], 2)
            self.assertEqual(report["databases"][DB_NAME]["baseline_version"], 1)

    def test_deleting_column_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            schemas, baseline = self.make_fixture(tmp_path)
            without_body = [c for c in BASE_COLUMNS if c[0] != "body"]
            write_version(schemas, 2, [entity("notes", without_body)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            report = json.loads(result.stdout)
            self.assertEqual(report["status"], "failed")
            self.assertTrue(any(
                "column removed: body" in error for error in report["errors"]
            ), report["errors"])

            # Same failure when the column vanishes in the baseline version.
            write_version(schemas, 1, [entity("notes", without_body)])
            (schemas / DB_NAME / "2.json").unlink()
            same_version = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(same_version.returncode, 1)
            self.assertIn("column removed: body", same_version.stdout)

    def test_deleting_table_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            schemas, baseline = self.make_fixture(tmp_path)
            extra = entity("other", [("id", "TEXT", True, True)])
            write_version(schemas, 1, [
                entity("notes", BASE_COLUMNS), extra,
            ])
            self.assertEqual(
                self.run_script("--schemas", schemas, "--write-baseline", baseline).returncode,
                0,
            )
            write_version(schemas, 2, [entity("notes", BASE_COLUMNS)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("table removed: other", result.stdout)

    def test_incompatible_type_or_nullability_change_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            schemas, baseline = self.make_fixture(tmp_path)
            changed_type = [
                ("id", "TEXT", True, True),
                ("title", "INTEGER", False, False),
                ("body", "TEXT", True, False),
            ]
            write_version(schemas, 2, [entity("notes", changed_type)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("incompatible column change", result.stdout)

            changed_null = [
                ("id", "TEXT", True, True),
                ("title", "TEXT", True, False),
                ("body", "TEXT", True, False),
            ]
            write_version(schemas, 2, [entity("notes", changed_null)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("incompatible column change", result.stdout)

    def test_added_column_without_version_bump_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            schemas, baseline = self.make_fixture(Path(tmp))
            added_columns = BASE_COLUMNS + [("created_at", "INTEGER", True, False)]
            write_version(schemas, 1, [entity("notes", added_columns)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("without a schema version bump", result.stdout)

    def test_non_contiguous_versions_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            schemas, baseline = self.make_fixture(tmp_path)
            write_version(schemas, 3, [entity("notes", BASE_COLUMNS)])
            result = self.run_script(
                "--schemas", schemas, "--baseline", baseline, "--json"
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("not contiguous", result.stdout)


if __name__ == "__main__":
    unittest.main()
