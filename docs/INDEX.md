# INDEX — документы репозитория

**Порядок и статусы работ:** только `PLAN-OF-RECORD.md` — внешний shared-документ рабочей сессии, в репозиторий не копируется. Этот индекс описывает роли документов репозитория и не задаёт очередь. Старые планы помечены баннером «не источник порядка» и сохранены как история.

## 1. Правила, сборка и гейты

| Документ | Роль |
|---|---|
| [AGENTS.md](../AGENTS.md) | краткие рабочие правила агента: границы, spec-first, single-owner, root cause, проверки |
| [README.md](../README.md) | обзор продукта и проекта |
| [BUILDING.md](../BUILDING.md) | сборка native-зависимостей и приложения |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | политика зеркала и pull request |
| [SECURITY.md](../SECURITY.md) | политика сообщения об уязвимостях и обзор security-гейтов |
| [THIRD_PARTY_LICENSES.md](../THIRD_PARTY_LICENSES.md) | сторонние лицензии |
| [docs/SUPPLY_CHAIN.md](SUPPLY_CHAIN.md) | supply-chain pins, checksums, secret/license/audit gates, redaction и native search hardening (P-39) |
| [docs/APK_INVENTORY.md](APK_INVENTORY.md) | статический inventory Android-исходников/assets/ресурсов/зависимостей без сборки APK (P-39) |
| [docs/architecture/POLICY.md](architecture/POLICY.md) | архитектурная политика, baseline-исключения, changed closure |
| [config/lint/README.md](../config/lint/README.md) | lint- и warning-baselines |
| [docs/TEST_MANIFEST.md](TEST_MANIFEST.md) | реестр тестовых suite-ов и unrun-статусов |
| [docs/COVERAGE.md](COVERAGE.md) | измерение покрытия и floors |
| [docs/ROOM_SCHEMA.md](ROOM_SCHEMA.md) | Room schema export, миграции и additive ratchet |
| [docs/RELEASE_BOUNDARY.md](RELEASE_BOUNDARY.md) | credentials fail-closed, release signing, cleartext, ABI splits |
| [docs/STARTUP_TELEMETRY.md](STARTUP_TELEMETRY.md) | staged init, cold-start stages/marks, release telemetry, dev-only gates (P-38, P-44) |
| [docs/PERF_EVIDENCE_GATE.md](PERF_EVIDENCE_GATE.md) | performance baseline manifest, scenarios S1–S7, synthetic fixtures and Evidence Gate harness (P-42; G2/G3 gated) |
| [docs/HTTP_CLIENTS.md](HTTP_CLIENTS.md) | shared OkHttp pool/dispatcher for the 13 non-LLM/non-catalog clients, tests and boundaries (P-49) |
| [docs/PROVIDER_SUMMARY_PERSISTENCE.md](PROVIDER_SUMMARY_PERSISTENCE.md) | provider summary metadata index, per-instance generation, O(N+M) scan and coalesced saveConfig persistence (P-43c) |
| [docs/PROVIDER_SESSION_RESOLUTION.md](PROVIDER_SESSION_RESOLUTION.md) | suspend/IO provider resolution contract for session open, staleness checks and bounded image-token cache (P-45c) |
| [docs/BACKGROUND_WORK.md](BACKGROUND_WORK.md) | event-driven orphan sweep, signal-based `DynamicGate`, bounded MCP live baselines, network journal wiring, deferred install history and P-48 `[НП]` boundaries |
| [docs/HOOKS.md](HOOKS.md) | executable hooks 2.0: seven events, process/command sandbox via PRoot, JSON stdin/stdout, exit 0/2, trust/digest, redaction, engine wiring and P-52 boundaries |
| [docs/COMMANDS.md](COMMANDS.md) | user Markdown commands and external-agent import: discovery roots/PRoot mapping, frontmatter, expansion, reserved built-ins, copy/symlink import and P-53 UI-parked boundaries |
| [docs/SKILLS.md](SKILLS.md) | live skill catalog: roots/PRoot mapping, SKILL.md parsing, 300 ms watcher/debounce, append-only 20k listing + persisted delta, `Skill` tool contract and P-54 UI-parked boundaries |
| [docs/MCP.md](MCP.md) | MCP parity: per-tool `mcp__server__tool` exposure + token budget, safety annotations, deferred ToolSearch/WaitForMcpServers/alwaysLoad, OAuth discovery/DCR/two-phase/single-flight refresh, server config/staleness and P-57 UI-parked boundaries |
| [docs/MODEL_DESCRIPTOR.md](MODEL_DESCRIPTOR.md) | immutable model descriptor/capabilities, frozen turn snapshot, pre-executor validation and `/v1/models` baseModel merge (P-20) |
| [docs/PROVIDER_CONFIG_OPTIONS.md](PROVIDER_CONFIG_OPTIONS.md) | declarative dialect option maps, builtin→fetched→overrides layers, deterministic model selection and PP-005/PP-007 decisions (P-21) |
| [docs/PROVIDER_USAGE_AND_PREFLIGHT.md](PROVIDER_USAGE_AND_PREFLIGHT.md) | usage/cache normalization, per-attempt ledger, context anchor and preflight max-output policy (P-22) |
| [docs/PROVIDER_REASONING_AUTH_REDACTION.md](PROVIDER_REASONING_AUTH_REDACTION.md) | structured reasoning replay (signed/redacted/opaque), per-attempt dynamic auth and request-log redaction (P-23) |
| [deps/ISH_INTEGRATION.md](../deps/ISH_INTEGRATION.md) | заметки интеграции iSH-зависимости |

## 2. Спецификации поведения

- [docs/RUST_MIGRATION_SPEC.md](RUST_MIGRATION_SPEC.md) — нативные Rust-демоны вместо PRoot+интерпретаторов.
- [docs/PARALLEL_TOOL_ENGINE_SPEC.md](PARALLEL_TOOL_ENGINE_SPEC.md) — параллельное выполнение инструментов.
- [docs/SUBAGENT_ZCODE_STYLE_SPEC.md](SUBAGENT_ZCODE_STYLE_SPEC.md) — субагенты и защита ввода.
- [docs/M_R2_TOOL_MAPPING.md](M_R2_TOOL_MAPPING.md) — маппинг Telegram Vault на grammers.
- [docs/specs/debug-server-api.md](specs/debug-server-api.md), [docs/specs/minis-url-scheme.md](specs/minis-url-scheme.md), [docs/specs/ios-sandbox-ish-summary.md](specs/ios-sandbox-ish-summary.md) — прикладные спецификации.

## 3. Доказательства, аудит и шаблоны

Исторические материалы; не источник порядка и не актуальный статус.

- [docs/BASELINE_2026-10-19.md](BASELINE_2026-10-19.md) — зафиксированный baseline этапа Telegram vault.
- [docs/KNOWN_ISSUES_v144.md](KNOWN_ISSUES_v144.md) — исторический known-issue vc144.
- [docs/REVIEW_vc144_vault_chain.md](REVIEW_vc144_vault_chain.md) — ревью vault chain.
- [REVIEW_BRIEF_B11.md](../REVIEW_BRIEF_B11.md) — исторический ревью-бриф B1.1.
- [review/C_compact_filter.md](../review/C_compact_filter.md) — историческое ревью compact-фильтра.
- [REVIEWS/evidence/20261104/](../REVIEWS/evidence/20261104/) и [REVIEWS/evidence/20261108/](../REVIEWS/evidence/20261108/) — evidence-пакеты ревью.
- [.github/pull_request_template.md](../.github/pull_request_template.md) и [.github/ISSUE_TEMPLATE/bug_report.md](../.github/ISSUE_TEMPLATE/bug_report.md) — шаблоны GitHub.

## 4. Архив и старые планы (не источник порядка)

Документы сохранены как история; их статусы не обновляются.

- [AGENT_PLAN.md](../AGENT_PLAN.md) — старый «железный план» (27.10).
- [FIXES_TABLE.md](../FIXES_TABLE.md) — старая мастер-таблица правок.
- [ROADMAP_MEMORY.md](../ROADMAP_MEMORY.md) — старая долговременная память планов.
- [IMPLEMENTED_CHANGELOG.md](../IMPLEMENTED_CHANGELOG.md) — исторический реестр реализованного.
- [builds/CHANGELOG.md](../builds/CHANGELOG.md) — лог сборок.

## 5. Встроенные runtime-документы (не планы проекта)

- `src/android/app/src/main/assets/skills/*.md` — встроенные skills приложения.
- `src/android/app/src/main/assets/default_mount/usr/local/lib/minis-avito/{README,SKILL,TRAPS,FASTSCAN}.md` и `.../minis-uicopy/GUIDE.md` — документация, поставляемая в rootfs.

Это runtime-контент приложения; он не задаёт порядок работ в репозитории.

## 6. Внешние директивы

- `PLAN-OF-RECORD.md` — единственный источник порядка и статусов частиц.
- UI-директива (`B53-UI-DIRECTIVE.md` и решения UI-сессии) — отдельный UI-трек; не дублируется здесь.

## 7. Проверки документов и гигиены

| Команда | Что проверяет |
|---|---|
| `python3 scripts/check_docs_links.py` | битые локальные ссылки и отсутствующие файлы во всех `*.md` |
| `python3 scripts/check_push_guard.py --target HEAD` | чистый worktree и target=HEAD; pre-push hook `.githooks/pre-push` |
| `python3 scripts/check_workspace_freshness.py` | свежесть относительно default branch; единый resolver `scripts/git_policy.py` |
| `python3 -m unittest discover -s scripts/tests -v` | regression-тесты гейтов, включая link-check и guard-скрипты |
| `python3 scripts/check_secrets.py --root .` | secret scan по tracked-тексту (P-39) |
| `python3 scripts/check_supply_chain.py --root .` | SHA-pin actions, Gradle wrapper, checksums загрузок, native binary pins (P-39) |
| `python3 scripts/check_license_inventory.py --root .` | license/NOTICE inventory против прямых зависимостей и assets (P-39) |
