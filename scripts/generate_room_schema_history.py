#!/usr/bin/env python3
"""[P-04] Reconstruct historical Room schema JSON files (1..N-1).

Room only exports the CURRENT database version (17.json / 6.json). Migration
tests need every historical version so MigrationTestHelper can create a
database at version V and run the real migrations forward. This script derives
those historical files from the current exported schema by reversing the
documented migration DDL in AppDatabase / ProviderDatabase (no migration is
modified). Current schema files are never rewritten.

The output is deterministic and committed under:
  src/android/app/schemas/com.openminis.app.data.db.AppDatabase/<1..16>.json
  src/android/app/schemas/com.openminis.app.data.db.ProviderDatabase/<1..5>.json
"""
import copy
import hashlib
import json
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SCHEMAS = REPO_ROOT / "src" / "android" / "app" / "schemas"
APP_DIR = SCHEMAS / "com.openminis.app.data.db.AppDatabase"
PROVIDER_DIR = SCHEMAS / "com.openminis.app.data.db.ProviderDatabase"

APP_TARGET = 17
PROVIDER_TARGET = 6


def load_schema(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def build_create_sql(fields, primary_key, foreign_keys) -> str:
    auto_pk = primary_key.get("autoGenerate", False) and len(primary_key["columnNames"]) == 1
    auto_col = primary_key["columnNames"][0] if auto_pk else None
    parts = []
    for field in fields:
        column = field["columnName"]
        definition = f"`{column}` {field['affinity']}"
        if auto_col is not None and column.lower() == auto_col.lower():
            definition += " PRIMARY KEY AUTOINCREMENT"
        if field.get("notNull"):
            definition += " NOT NULL"
        if field.get("defaultValue") is not None:
            definition += f" DEFAULT {field['defaultValue']}"
        parts.append(definition)
    sql = "CREATE TABLE IF NOT EXISTS `${TABLE_NAME}` (" + ", ".join(parts)
    if not auto_pk:
        pk_columns = ", ".join(f"`{c}`" for c in primary_key["columnNames"])
        sql += f", PRIMARY KEY({pk_columns})"
    for foreign_key in foreign_keys:
        columns = ", ".join(f"`{c}`" for c in foreign_key["columns"])
        referenced = ", ".join(f"`{c}`" for c in foreign_key["referencedColumns"])
        sql += (
            f", FOREIGN KEY({columns}) REFERENCES `{foreign_key['table']}`({referenced})"
            f" ON UPDATE {foreign_key['onUpdate']} ON DELETE {foreign_key['onDelete']} "
        )
    return sql + ")"


def select_fields(proto: dict, keep) -> list:
    by_name = {field["columnName"]: field for field in proto["fields"]}
    return [copy.deepcopy(by_name[name]) for name in keep]


def select_indices(proto: dict, keep) -> list:
    by_name = {index["name"]: index for index in proto.get("indices", [])}
    return [copy.deepcopy(by_name[name]) for name in keep]


def make_entity(proto: dict, fields=None, indices=None, table_name=None) -> dict:
    entity = copy.deepcopy(proto)
    if table_name is not None:
        entity["tableName"] = table_name
    if fields is not None:
        entity["fields"] = fields
    if indices is not None:
        entity["indices"] = indices
    entity["createSql"] = build_create_sql(
        entity["fields"], entity["primaryKey"], entity.get("foreignKeys", [])
    )
    return entity


def legacy_agent_run_index() -> dict:
    return {
        "name": "idx_sessions_agent_run",
        "unique": False,
        "columnNames": ["agent_run_id"],
        "orders": [],
        "createSql": (
            "CREATE INDEX IF NOT EXISTS `idx_sessions_agent_run` "
            "ON `${TABLE_NAME}` (`agent_run_id`)"
        ),
    }


def with_identity_hash(doc: dict, version: int) -> dict:
    doc = copy.deepcopy(doc)
    database = doc["database"]
    database["version"] = version
    digest = hashlib.md5(
        json.dumps(database["entities"], sort_keys=True, separators=(",", ":")).encode(
            "utf-8"
        )
    ).hexdigest()
    database["identityHash"] = digest
    setup = list(database.get("setupQueries", []))
    if len(setup) >= 2:
        setup[1] = (
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) "
            f"VALUES(42, '{digest}')"
        )
    database["setupQueries"] = setup
    return doc


def app_entities(proto_by_name: dict, version: int) -> list:
    sessions_fields = [
        "id", "title", "model_id", "created_at", "updated_at", "category",
    ]
    if version >= 2:
        sessions_fields += ["last_message", "model_binding"]
    if version >= 4:
        sessions_fields += ["source", "memory_enabled", "pinned_at", "edit_count"]
    if version >= 6:
        sessions_fields += ["thinking_override"]
    if version >= 11:
        sessions_fields += ["agent_run_id", "agent_role", "is_agent_showcase"]
    if version >= 13:
        sessions_fields += ["auto_mode_enabled", "subagents_enabled"]
    if version >= 14:
        sessions_fields += ["auto_mode_armed", "auto_mode_state"]
    sessions_proto = proto_by_name["sessions"]
    session_indices = select_indices(sessions_proto, [])
    if 11 <= version <= 14:
        session_indices = [legacy_agent_run_index()]
    elif version >= 17:
        session_indices = copy.deepcopy(sessions_proto["indices"])
    sessions = make_entity(
        sessions_proto,
        fields=select_fields(sessions_proto, sessions_fields),
        indices=session_indices,
    )

    messages_fields = [
        "id", "session_id", "role", "parts_json", "created_at", "token_usage",
        "sort_order",
    ]
    if version >= 3:
        messages_fields += ["reasoning_content"]
    if version >= 4:
        messages_fields += ["stream_interrupt_count", "updated_at"]
    if version >= 10:
        messages_fields += ["error_info"]
    if version >= 16:
        messages_fields += ["source_prompt_ids"]
    messages_proto = proto_by_name["messages"]
    message_indices = select_indices(
        messages_proto, ["index_messages_session_id_sort_order"]
    )
    if version >= 17:
        message_indices = copy.deepcopy(messages_proto["indices"])
    messages = make_entity(
        messages_proto,
        fields=select_fields(messages_proto, messages_fields),
        indices=message_indices,
    )

    entities = [sessions, messages]

    if version >= 4:
        compact_fields = [
            "id", "session_id", "summary", "first_kept_sort_order",
            "compacted_count", "created_at", "ui_boundary_sort_order",
            "boundary_message_id",
        ]
        if version >= 5:
            compact_fields += [
                "first_kept_message_id", "last_compacted_message_id",
            ]
        if version >= 8:
            compact_fields += ["version"]
        compact_proto = proto_by_name["compact_markers"]
        compact_indices = select_indices(
            compact_proto, ["index_compact_markers_session_id"]
        )
        if version >= 5:
            compact_indices = copy.deepcopy(compact_proto["indices"])
        entities.append(
            make_entity(
                compact_proto,
                fields=select_fields(compact_proto, compact_fields),
                indices=compact_indices,
            )
        )

    webapp_proto = proto_by_name["webapp_shortcuts"]
    if 7 <= version <= 8:
        entities.append(
            make_entity(
                webapp_proto,
                fields=copy.deepcopy(webapp_proto["fields"]),
                indices=[],
                table_name="pwa_shortcuts",
            )
        )
    elif version >= 9:
        entities.append(copy.deepcopy(webapp_proto))

    if version >= 12:
        entities.append(copy.deepcopy(proto_by_name["deleted_messages"]))

    return entities


def provider_entities(proto_by_name: dict, version: int) -> list:
    instance_fields = [
        "id", "label", "provider_type", "credential_type", "custom_base_url",
        "append_v1_suffix", "use_responses_api", "custom_user_agent",
        "is_enabled", "sort_order", "created_at",
    ]
    if version >= 2:
        instance_fields += ["azure_mode"]
    if version >= 3:
        instance_fields += ["image_endpoint_mode", "image_endpoint_resolved"]
    if version >= 5:
        instance_fields += ["folder"]
    instances_proto = proto_by_name["provider_instances"]
    instances = make_entity(
        instances_proto,
        fields=select_fields(instances_proto, instance_fields),
        indices=[],
    )

    entities = [
        instances,
        copy.deepcopy(proto_by_name["provider_model_entries"]),
        copy.deepcopy(proto_by_name["provider_model_groups"]),
        copy.deepcopy(proto_by_name["provider_agent_loop_ids"]),
        copy.deepcopy(proto_by_name["provider_config_meta"]),
    ]
    if version >= 4:
        entities.append(copy.deepcopy(proto_by_name["agent_graphs"]))
    if version >= 6:
        entities += [
            copy.deepcopy(proto_by_name["agent_tasks"]),
            copy.deepcopy(proto_by_name["task_status_history"]),
            copy.deepcopy(proto_by_name["agent_mailbox"]),
            copy.deepcopy(proto_by_name["mission_log"]),
        ]
    return entities


def self_check_current(doc: dict, name: str) -> None:
    for entity in doc["database"]["entities"]:
        rebuilt = build_create_sql(
            entity["fields"], entity["primaryKey"], entity.get("foreignKeys", [])
        )
        if rebuilt != entity["createSql"]:
            raise SystemExit(
                f"createSql reconstruction mismatch for {name}.{entity['tableName']}:\n"
                f"expected {entity['createSql']}\nrebuilt  {rebuilt}"
            )


def write_version(directory: Path, template: dict, version: int, entities: list) -> None:
    doc = copy.deepcopy(template)
    doc["database"]["entities"] = entities
    doc["database"]["views"] = []
    doc = with_identity_hash(doc, version)
    path = directory / f"{version}.json"
    path.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main() -> int:
    app_current = load_schema(APP_DIR / f"{APP_TARGET}.json")
    provider_current = load_schema(PROVIDER_DIR / f"{PROVIDER_TARGET}.json")
    self_check_current(app_current, "AppDatabase")
    self_check_current(provider_current, "ProviderDatabase")

    app_proto = {
        entity["tableName"]: entity
        for entity in app_current["database"]["entities"]
    }
    provider_proto = {
        entity["tableName"]: entity
        for entity in provider_current["database"]["entities"]
    }

    for version in range(1, APP_TARGET):
        write_version(APP_DIR, app_current, version, app_entities(app_proto, version))
    for version in range(1, PROVIDER_TARGET):
        write_version(
            PROVIDER_DIR,
            provider_current,
            version,
            provider_entities(provider_proto, version),
        )

    print(
        f"wrote AppDatabase 1..{APP_TARGET - 1} and "
        f"ProviderDatabase 1..{PROVIDER_TARGET - 1} historical schemas"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
