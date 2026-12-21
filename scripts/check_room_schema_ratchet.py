#!/usr/bin/env python3
"""[P-04] Additive-only Room schema ratchet.

Compares the CURRENT (highest-version) exported Room schema JSON of every
database under src/android/app/schemas against a reviewed baseline snapshot in
config/room/schema-baseline.json.

Policy:
  * version == baseline version -> schema must be identical at table/column/
    index/foreign-key/primary-key level; any schema edit without a version bump
    fails.
  * version > baseline version -> additive only: every baseline table, column,
    index, foreign key and primary-key definition must still exist with the
    same definition (affinity, notNull, primary-key membership, default value,
    index columns/orders/uniqueness, foreign-key actions). New tables, columns,
    indices and foreign keys are allowed; removals or incompatible changes fail.
  * version < baseline version -> fail (schema downgraded).

A deliberate destructive migration is allowed only by updating the baseline in
a reviewed commit (same reviewed-update model as the P-03 ledger).
"""
import argparse
import json
import sys
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SCHEMAS = REPO_ROOT / "src" / "android" / "app" / "schemas"
DEFAULT_BASELINE = REPO_ROOT / "config" / "room" / "schema-baseline.json"

REASON = (
    "P-04 additive-only Room schema ratchet baseline: current exported Room "
    "schemas (AppDatabase v19, ProviderDatabase v7). Future migrations may add "
    "tables/columns/indices/foreign keys; dropping them or changing affinities, "
    "nullability, defaults, uniqueness, index order, foreign-key actions or "
    "primary-key definitions requires a reviewed baseline update."
)
BASELINE_SCHEMA = 2


class SchemaError(Exception):
    pass


def load_current_database(directory: Path) -> dict:
    if not directory.is_dir():
        raise SchemaError(f"schema directory does not exist: {directory}")
    versions = sorted(
        int(path.stem)
        for path in directory.glob("*.json")
        if path.stem.isdigit()
    )
    if not versions:
        raise SchemaError(f"no schema JSON files in {directory}")
    expected = list(range(1, versions[-1] + 1))
    if versions != expected:
        missing = sorted(set(expected) - set(versions))
        raise SchemaError(
            f"{directory.name}: schema versions are not contiguous 1..{versions[-1]}; "
            f"missing {missing}"
        )
    latest = versions[-1]
    path = directory / f"{latest}.json"
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise SchemaError(f"cannot read {path}: {exc}")
    database = doc.get("database")
    if not isinstance(database, dict):
        raise SchemaError(f"{path}: missing database object")
    declared = database.get("version")
    if declared != latest:
        raise SchemaError(
            f"{path}: database.version={declared!r} does not match filename version {latest}"
        )
    entities = database.get("entities")
    if not isinstance(entities, list) or not entities:
        raise SchemaError(f"{path}: missing entities")
    return {"version": latest, "entities": entities}


def string_list(value, context: str) -> list:
    if value is None:
        return []
    if not isinstance(value, list):
        raise SchemaError(f"{context}: expected a list, got {value!r}")
    return [str(item) for item in value]


def entity_signature(entity: dict) -> dict:
    table = entity.get("tableName")
    primary_key = entity.get("primaryKey") or {}
    pk_columns = string_list(primary_key.get("columnNames"), f"{table}.primaryKey")
    pk_columns_lower = {column.lower() for column in pk_columns}
    columns = {}
    for field in entity.get("fields", []):
        name = field.get("columnName")
        if not isinstance(name, str) or not name:
            raise SchemaError(f"entity {table!r}: invalid field {field!r}")
        columns[name] = {
            "affinity": field.get("affinity"),
            "notNull": bool(field.get("notNull")),
            "primaryKey": name.lower() in pk_columns_lower,
            "defaultValue": field.get("defaultValue"),
        }

    indices = []
    for index in entity.get("indices") or []:
        name = index.get("name")
        if not isinstance(name, str) or not name:
            raise SchemaError(f"entity {table!r}: invalid index {index!r}")
        indices.append({
            "name": name,
            "unique": bool(index.get("unique")),
            "columnNames": string_list(
                index.get("columnNames"), f"{table}.{name}.columnNames"
            ),
            "orders": string_list(index.get("orders"), f"{table}.{name}.orders"),
        })
    indices.sort(key=lambda item: (
        item["name"], item["columnNames"], item["orders"], item["unique"],
    ))

    foreign_keys = []
    for foreign_key in entity.get("foreignKeys") or []:
        referenced_table = foreign_key.get("table")
        if not isinstance(referenced_table, str) or not referenced_table:
            raise SchemaError(f"entity {table!r}: invalid foreign key {foreign_key!r}")
        foreign_keys.append({
            "table": referenced_table,
            "columns": string_list(
                foreign_key.get("columns"), f"{table}.foreignKey.columns"
            ),
            "referencedColumns": string_list(
                foreign_key.get("referencedColumns"),
                f"{table}.foreignKey.referencedColumns",
            ),
            "onDelete": foreign_key.get("onDelete"),
            "onUpdate": foreign_key.get("onUpdate"),
        })
    foreign_keys.sort(key=lambda item: (
        item["table"],
        item["columns"],
        item["referencedColumns"],
        str(item["onDelete"]),
        str(item["onUpdate"]),
    ))

    return {
        "columns": columns,
        "indices": indices,
        "foreignKeys": foreign_keys,
        "primaryKey": {
            "autoGenerate": bool(primary_key.get("autoGenerate")),
            "columnNames": pk_columns,
        },
    }


def snapshot_from_entities(entities: list) -> dict:
    result = {}
    for entity in entities:
        table = entity.get("tableName")
        if not isinstance(table, str) or not table:
            raise SchemaError(f"entity without tableName: {entity!r}")
        result[table] = entity_signature(entity)
    return result


def load_current_schemas(schemas_root: Path) -> dict:
    if not schemas_root.is_dir():
        raise SchemaError(f"schemas root does not exist: {schemas_root}")
    databases = {}
    for directory in sorted(path for path in schemas_root.iterdir() if path.is_dir()):
        loaded = load_current_database(directory)
        databases[directory.name] = {
            "version": loaded["version"],
            "entities": snapshot_from_entities(loaded["entities"]),
        }
    if not databases:
        raise SchemaError(f"no database schema directories in {schemas_root}")
    return databases


def make_baseline(schemas_root: Path) -> dict:
    databases = load_current_schemas(schemas_root)
    return {
        "schema": BASELINE_SCHEMA,
        "created_at": date.today().isoformat(),
        "reason": REASON,
        "databases": databases,
    }


def compare_database(name: str, current: dict, baseline: dict) -> list:
    errors = []
    current_version = current["version"]
    base_version = baseline.get("version")
    if not isinstance(base_version, int):
        return [f"{name}: baseline has no integer version"]
    if current_version < base_version:
        errors.append(
            f"{name}: schema version {current_version} is lower than baseline {base_version}"
        )
        return errors

    base_entities = baseline.get("entities")
    if not isinstance(base_entities, dict):
        return [f"{name}: baseline has no entities map"]
    current_entities = current["entities"]

    for table in sorted(set(base_entities) - set(current_entities)):
        errors.append(f"{name}: table removed: {table}")
    for table, base_entity in sorted(base_entities.items()):
        if table not in current_entities:
            continue
        current_entity = current_entities[table]
        base_columns = (base_entity or {}).get("columns")
        if not isinstance(base_columns, dict):
            errors.append(f"{name}.{table}: baseline table has no columns map")
            continue
        current_columns = current_entity["columns"]
        for column in sorted(set(base_columns) - set(current_columns)):
            errors.append(f"{name}.{table}: column removed: {column}")
        for column, base_sig in sorted(base_columns.items()):
            if column not in current_columns:
                continue
            current_sig = current_columns[column]
            if current_sig != base_sig:
                errors.append(
                    f"{name}.{table}.{column}: incompatible column change "
                    f"(baseline {base_sig} -> current {current_sig})"
                )

        base_indices = {
            item["name"]: item for item in (base_entity or {}).get("indices", [])
        }
        current_indices = {
            item["name"]: item for item in current_entity.get("indices", [])
        }
        for index_name in sorted(set(base_indices) - set(current_indices)):
            errors.append(f"{name}.{table}: index removed: {index_name}")
        for index_name, base_index in sorted(base_indices.items()):
            if index_name not in current_indices:
                continue
            if current_indices[index_name] != base_index:
                errors.append(
                    f"{name}.{table}.{index_name}: incompatible index change "
                    f"(baseline {base_index} -> current {current_indices[index_name]})"
                )

        base_foreign_keys = (base_entity or {}).get("foreignKeys", [])
        current_foreign_keys = current_entity.get("foreignKeys", [])
        for base_foreign_key in base_foreign_keys:
            if base_foreign_key not in current_foreign_keys:
                errors.append(
                    f"{name}.{table}: foreign key changed or removed "
                    f"(baseline {base_foreign_key}, current {current_foreign_keys})"
                )

        base_primary_key = (base_entity or {}).get("primaryKey")
        current_primary_key = current_entity.get("primaryKey")
        if base_primary_key is not None and current_primary_key != base_primary_key:
            errors.append(
                f"{name}.{table}: incompatible primary key change "
                f"(baseline {base_primary_key} -> current {current_primary_key})"
            )

    if current_version == base_version:
        for table in sorted(set(current_entities) - set(base_entities)):
            errors.append(
                f"{name}: table {table} appeared without a schema version bump"
            )
        for table, current_entity in sorted(current_entities.items()):
            if table not in base_entities:
                continue
            base_entity = base_entities[table] or {}
            base_columns = base_entity.get("columns", {})
            for column in sorted(set(current_entity["columns"]) - set(base_columns)):
                errors.append(
                    f"{name}.{table}: column {column} appeared without a schema version bump"
                )
            base_index_names = {
                item["name"] for item in base_entity.get("indices", [])
            }
            for index_name in sorted(
                {item["name"] for item in current_entity.get("indices", [])}
                - base_index_names
            ):
                errors.append(
                    f"{name}.{table}: index {index_name} appeared without a schema version bump"
                )
            base_foreign_keys = base_entity.get("foreignKeys", [])
            for foreign_key in current_entity.get("foreignKeys", []):
                if foreign_key not in base_foreign_keys:
                    errors.append(
                        f"{name}.{table}: foreign key {foreign_key} appeared "
                        "without a schema version bump"
                    )
    return errors


def evaluate(schemas_root: Path, baseline_doc: dict) -> dict:
    errors = []
    try:
        current_databases = load_current_schemas(schemas_root)
    except SchemaError as exc:
        return {"status": "failed", "errors": [str(exc)], "databases": {}}

    baseline_databases = baseline_doc.get("databases")
    if not isinstance(baseline_databases, dict):
        return {
            "status": "failed",
            "errors": ["baseline has no databases map"],
            "databases": {},
        }
    for name in sorted(set(current_databases) - set(baseline_databases)):
        errors.append(f"{name}: database is missing from the ratchet baseline")
    for name in sorted(set(baseline_databases) - set(current_databases)):
        errors.append(f"{name}: baseline database schema is missing from {schemas_root}")

    details = {}
    for name in sorted(current_databases):
        current = current_databases[name]
        details[name] = {
            "version": current["version"],
            "baseline_version": (baseline_databases.get(name) or {}).get("version"),
            "tables": len(current["entities"]),
            "columns": sum(
                len(entity["columns"]) for entity in current["entities"].values()
            ),
            "indices": sum(
                len(entity["indices"]) for entity in current["entities"].values()
            ),
            "foreignKeys": sum(
                len(entity["foreignKeys"]) for entity in current["entities"].values()
            ),
            "errors": [],
        }
        baseline = baseline_databases.get(name)
        if not isinstance(baseline, dict):
            continue
        db_errors = compare_database(name, current, baseline)
        details[name]["errors"] = db_errors
        errors.extend(db_errors)

    return {
        "status": "failed" if errors else "ok",
        "errors": errors,
        "databases": details,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="[P-04] Room schema additive ratchet")
    parser.add_argument("--schemas", type=Path, default=DEFAULT_SCHEMAS)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--write-baseline", type=Path, default=None, metavar="PATH")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    if args.write_baseline is not None:
        try:
            doc = make_baseline(args.schemas)
        except SchemaError as exc:
            print(f"ROOM SCHEMA RATCHET ERROR: {exc}", file=sys.stderr)
            return 1
        args.write_baseline.parent.mkdir(parents=True, exist_ok=True)
        args.write_baseline.write_text(
            json.dumps(doc, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        if not args.json:
            print(f"wrote room schema baseline: {args.write_baseline}")
        return 0

    try:
        baseline_doc = json.loads(args.baseline.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"ROOM SCHEMA RATCHET ERROR: cannot read baseline {args.baseline}: {exc}", file=sys.stderr)
        return 1

    report = evaluate(args.schemas, baseline_doc)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True))
    else:
        for name, detail in sorted(report["databases"].items()):
            print(
                f"{name}: current v{detail['version']} / baseline "
                f"v{detail['baseline_version']}; tables={detail['tables']} "
                f"columns={detail['columns']} indices={detail['indices']} "
                f"foreignKeys={detail['foreignKeys']}"
            )
        if report["status"] == "ok":
            print(
                f"room schema ratchet OK: {len(report['databases'])} databases, "
                "no destructive schema change"
            )
        else:
            print(
                f"ROOM SCHEMA RATCHET FAILED: {len(report['errors'])} error(s)",
                file=sys.stderr,
            )
            for error in report["errors"]:
                print(f"  {error}", file=sys.stderr)
    return 0 if report["status"] == "ok" else 1


if __name__ == "__main__":
    raise SystemExit(main())
