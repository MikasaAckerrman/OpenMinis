# Live skill catalog and `Skill` tool (P-54)

[P-54] adds the code-only backend for the ZCode live skill catalog, delta skill
listing and on-demand `Skill` tool. It is JVM/static only (no G2/G3): the
existing Skills UI screen and `ChatViewModel` wiring are parked for the UI
track (handoff at the end). The existing `SkillPromptFragment` (10 skills /
4 500 chars) and `SkillRepository` behaviour are unchanged.

## Roots and Android/PRoot mapping

`SkillRoots` mirrors the ZCode root order: user `.zcode` then `.agents`,
project directories from the working directory up to the git worktree root
(or just the working directory without `.git`), `.zcode` before `.agents` at
each level. Priority is ascending, path identity is the dedupe key.

| Root | Host path (Android app) | Guest path (model) | Priority | Scope / source |
|---|---|---|---|---|
| Minis installed skills | `<filesDir>/minis-global/skills` | `/var/minis/skills` | 5 | `user` / `minis` |
| User ZCode skills | `<rootfs>/root/.zcode/skills` | `/root/.zcode/skills` | 10 | `user` / `zcode` |
| User agents skills | `<rootfs>/root/.agents/skills` | `/root/.agents/skills` | 20 | `user` / `agents` |
| Project ZCode skills | `<workspace>/.zcode/skills` | `/var/minis/workspace/.zcode/skills` | 30 | `project` / `zcode` |
| Project agents skills | `<workspace>/.agents/skills` | `/var/minis/workspace/.agents/skills` | 40 | `project` / `agents` |

- `<rootfs>` is `<filesDir>/alpine-rootfs`; `<workspace>` is
  `AgentWorkspaceStore.get(sessionId)` when present, otherwise
  `<filesDir>/minis-sessions/<sessionId>/workspace` (same mapping as P-53).
- `SkillRoots.userRoots(home, guestHome)` and
  `SkillRoots.projectRoots(workingDir, guestWorkspace)` implement the pure
  ZCode root order; `SkillRoots.projectRootsAt(workspace, guestWorkspace)`
  is the Android bridge's single-workspace variant. `SkillRoots.minisRoot`
  builds the Minis root.
- `SkillRoot.guestPath` maps a host root to the guest directory shown to the
  model; `SkillMetadata.hostPath`/`hostDirectory` always stay on the host.
  The Minis guest paths match `SkillRepository.skillMdPath(id)`:
  `/var/minis/skills/<id>/SKILL.md`.
- `SkillRoot.boundaryPath` (set by `SkillRoots` and the Android bridge)
  confines symlink targets to the mapped home/project/minis directory via a
  canonical-path check; pure callers with `boundaryPath = null` follow
  symlinks like ZCode user roots.

## Discovery and frontmatter

`SkillCatalogScanner.discover(roots, disabledPaths)` is pure JVM:

- Scans each root's own `SKILL.md` plus one-level child directories.
- Skips dot directories (except `.system`) and the ZCode excluded content
  names: `node_modules`, `dist`, `build`, `out`, `target`, `vendor`,
  `coverage`, `.cache`, `.next`, `.turbo`, `.venv`, `__pycache__`.
- Without frontmatter, a skill's name is its directory name and its
  description is empty. With frontmatter, `name` and `description` are
  required (errors `skill_missing_name` / `skill_missing_description` skip
  the skill). Flat YAML supports quoted scalars and `|`/`>` block scalars
  (with `-`/`+`), ignores indented lines, and warns on malformed lines
  (`skill_invalid_frontmatter`). Unknown keys are tolerated; all keys must be
  in `name`, `description`, `when_to_use`, `license`, `metadata` for
  `safeToAutoLoad = true`.
- `description` over 1024 chars is truncated without splitting a UTF-16
  surrogate pair and emits a `skill_description_too_long` warning.
- An empty frontmatter block (`---\n---`) is treated as absent frontmatter:
  the skill takes its directory name and an empty description (matching ZCode's
  falsy empty-string handling).
- `when_to_use` is parsed into metadata; `qualifiedName` is
  `<root.namespace>/<name>` when a namespace is set.
- Root directory probe/listing errors (other than missing/not-a-directory) and
  root `SKILL.md` probe errors emit `skill_scan_failed` for the root and
  return an empty root; the directory listing runs before the root `SKILL.md`
  is parsed so an unreadable root cannot leak a partial root skill. Root
  `SKILL.md` read errors emit `skill_read_failed` and keep other children.
  A child directory/`SKILL.md` probe error (EACCES, canonical failure) skips
  only that child and emits `skill_scan_failed` with the child path; other
  children still load.
- `disabledPaths` matches normalized and canonical real paths, so a symlink
  alias cannot bypass a disabled path. Skills are deduplicated by host path
  (`totalDiscovered` still counts every parsed occurrence).
- `SkillCatalogScanner.load(name, roots, disabledPaths, maxBytes)` caps reads
  at 100 000 bytes (`MAX_SKILL_BYTES`), strips frontmatter, trims the body and
  reports `bytesRead`, `sizeBytes`, `truncated`. `SkillCatalogParser.readContent`
  re-checks the canonical `hostPath` against `metadata.boundaryPath` right
  before reading, so a `SKILL.md` swapped to a symlink outside the boundary
  after the snapshot returns `null` (treated as a miss) instead of leaking
  content; symlinks to targets inside the boundary remain valid.
- Diagnostics use ZCode wire codes (`skill_scan_failed`,
  `skill_read_failed`, `skill_missing_name`, `skill_missing_description`,
  `skill_description_too_long`, `skill_invalid_frontmatter`).
- `SkillCatalogMatcher.find` resolves `name` or `qualifiedName` first, then
  the Minis directory id (compatibility with `SkillRepository.Skill.id`).

## Live snapshot, watcher and probe-on-miss

`LiveSkillCatalog` owns one in-memory `SkillLoadOutcome` snapshot and
implements `SkillCatalogPort`:

- Initial scan runs synchronously on construction. The snapshot is immutable
  and replaced atomically under a lock; readers never scan or parse.
- `SkillCatalogWatcher` is the event source. `AndroidSkillCatalogWatcher`
  (`tools`) puts directory `FileObserver`s on existing roots (or the nearest
  existing ancestor for a missing root, **including the boundary itself**:
  workspace for project roots, home for user roots, `minis-global` for the
  Minis root). Every event triggers a rebind: anchors are recomputed, watchers
  for no-longer-needed paths are stopped, new anchors (created root, created
  `.zcode`, recreated directory) get a fresh observer, and a directory
  identity change (`fileKey`) or `DELETE_SELF`/`MOVE_SELF` event recreates the
  observer even at the same path. The created/re-created root then receives
  subsequent directory-entry events. Each event calls `notifyChanged()`;
  `LiveSkillCatalog` applies a **300 ms trailing debounce**: a burst of events
  collapses to one rescan; the default constant is `WATCH_DEBOUNCE_MS = 300`.
- `flush()` skips the debounce and rescans immediately; concurrent refreshes
  are serialized by a `Mutex`. Refreshes run in an independent child of the
  catalog scope (`catalogScope.async`) and are awaited by the caller: if the
  caller is cancelled or times out (for example `SkillTool.execute`'s 30 s
  timeout), the call returns immediately while the in-flight scan finishes in
  the background and publishes the refreshed snapshot. A failed scan keeps the
  last adopted snapshot. Initial and refresh scans share a sequence ticket:
  a late initial scan never overwrites a newer adopted refresh, and a failed
  initial scan leaves the empty snapshot without incrementing `scanCount`.
- `loadSkill(name, maxBytes)` reads only the hit skill's `SKILL.md` body. On
  a snapshot miss, or when a listed file was deleted/unreadable/outside the
  boundary, it flushes once, re-checks, and either returns the fresh content or
  throws `SkillNotFoundError(name)` (`Skill not found: <name>`). Cancellation
  is checked before and after the flush; a cancelled call does not start a
  flush scan.
- `SkillCatalogRegistry` shares one `LiveSkillCatalog`/watcher per normalized
  root set + disabled paths (ref-counted views). A reused view flushes the
  shared entry; the last `close()` stops the watcher and releases the entry.
  A cancellation/failure during that flush releases the acquired reference,
  and a registry closed during acquire rejects the call with
  `Skill catalog registry is closed` instead of returning a view over a closed
  catalog. Views are idempotent/thread-safe on close; a closed view refuses
  `loadSkill`.
- `SkillCatalogBridge` (`tools`) maps the Android roots (`<filesDir>/alpine-rootfs`
  for the PRoot home, workspace from `CustomCommands`), converts
  `SkillRepository.Skill` rows to `SkillMetadata` (**compatibility with the
  existing Skills UI model**), builds a repository snapshot filtered by
  `isEnabledForSession`, and wires `recordSkillUse` by metadata id:
  `SkillCatalogBridge.snapshotFromRepository(repository, sessionId, dir)` calls
  `repository.ensureLoaded()` before reading `skills` (no partial/empty fresh
  lazy-or-auto-load snapshot), `metadataFromRepositorySkill`, `recordSkillUse`.
  `createRegistry()` builds a registry; `openCatalog(context, sessionId,
  repository = null)` acquires a view from the process-shared registry and
  wraps it so Minis-root skills respect `SkillRepository` enabled/session
  overrides (current/flush snapshots filter and `loadSkill` rejects a disabled
  skill with `SkillNotFoundError`); non-Minis PRoot/workspace skills pass
  through unchanged.

## Append-only listing (`skills_listing`)

`SkillListing` mirrors ZCode's delta listing and keeps the prompt prefix
stable (old lines are never rewritten):

- Heading: `The following skills are available for use with the Skill tool:`
  followed by a blank line and sorted rows (`displayName` = qualified name or
  name, case-insensitive then exact).
- Row: `- <displayName>: <description[ - when_to_use]><alias suffix> (file: <path>)`;
  description is capped at 250 chars using ZCode's `249 chars + "..."` rule;
  an empty `when_to_use` is treated as absent (no trailing `" - "`); qualified
  skills get ` (also loadable as <short name>)`.
- Each full row is fingerprinted with the first 16 lowercase hex chars of
  SHA-256. The fingerprint is based on the full row, never on the budget
  degraded form.
- A batch over the `20 000` char budget (`MAX_LISTING_CHARS`) degrades to
  names+paths for all rows; the names+paths form is also strictly capped:
  only the sorted prefix that fits the budget is announced and the remaining
  rows become the next delta batch (their fingerprints stay based on the full
  row). A row that alone exceeds the remaining budget is skipped so it cannot
  starve later shorter rows. Because fingerprints are unchanged, enlarging the
  budget later does not re-announce an already announced batch.
- `SkillListing.collect(outcome, entries, tools, budget)` replays
  `skills_listing` entry metadata (`source = "skills_listing"`,
  `skillsListingDelta = { names, fingerprints }`, equal lengths, unique
  fingerprints). Only rows whose fingerprint is not announced are emitted.
  Removals emit nothing; changed rows produce a new fingerprint and are
  re-announced; restoring identical content stays silent. Empty skill lists
  or tool lists without `Skill` emit nothing. Legacy records without a delta
  and malformed deltas (length mismatch/duplicate fingerprints) are ignored.
- Compacted history replay works the same way: replaying only the kept
  segment announces the missing rows; replaying the full chain is silent.
- `SkillListingCodec` JSON-encodes/decodes entries and metadata; malformed
  delta JSON decodes to a delta-less legacy entry (ignored by collect).
- `SkillListingStore` provides `InMemorySkillListingStore` and
  `FileSkillListingStore` (one JSONL file per session; session ids validated
  for separators, `.`/`..`, control chars and length ≤ 128). `load` returns
  `null` when existing persisted history cannot be read (missing files yield
  an empty list), and the collector fails closed on `null` instead of
  re-announcing. The store exposes `compact(sessionId, keptEntries)` / reset
  (atomic temp-file replace for the file store) and `withSessionLock`: the
  collector holds one shared per-session lock across load-compute-append, so
  concurrent collector instances on separate `FileSkillListingStore` objects
  append at most one delta.
- `SkillListingCollector.collect` accepts `effectiveEntries` (for compacted
  or rewound effective history) and otherwise loads stored history; it
  **persists it first**, and returns it only when append succeeded; a failed
  append returns null and marks nothing announced. Cold resume from the same
  file preserves the exact first content and appends only new rows.

## `Skill` tool contract

- Input: `skill` (required current name, exact from the listing) or legacy
  runtime alias `name`, plus optional `args`. Missing/blank/non-string name,
  non-string `args` (numbers/arrays/objects/booleans; absent or explicit
  `null` is accepted), or malformed JSON returns code **1**
  `Invalid skill format: ...` (for a non-string `args` the message is
  `Invalid skill format: args must be a string`). The legacy alias is
  declared in `SkillTool.capabilities().argAliases` as `name -> skill`, so
  registering `EngineToolAdapter` in `ToolRegistry` publishes it and
  `ToolArgsNormalizer`/`ToolPreflight` accept and normalize `{"name": ...}`
  even though the schema's required field remains `skill`.
- Loading: 100 000 byte cap (`MAX_SKILL_BYTES`); body uses the shared port
  (snapshot hit → read body; miss/deleted/outside-boundary → flush once →
  re-check). `readContent` revalidates the canonical boundary before reading.
- Unknown skill returns code **2** `Unknown skill: <name>`; when a candidate
  is within Levenshtein distance ≤ 2 it appends
  `. Did you mean <candidate>?` (display names first, then short names; skip
  the requested name itself). Generic load errors return code **3**
  `Skill load failed: ...`.
- Successful output (ZCode format, blank lines removed):

  ```
  <skill_content name="demo">
  # Skill: demo
  <body>
  Base directory for this skill: /var/minis/skills/demo
  Relative paths in this skill are relative to this base directory.
  [Skill content truncated]
  </skill_content>
  ```

  `${CLAUDE_SKILL_DIR}` and `${ZCODE_SKILL_DIR}` in the body are replaced
  with the base directory; `[Skill content truncated]` appears only when the
  byte cap truncated the body. `onLoaded(metadata)` fires only on success
  (the bridge uses it to call `SkillRepository.recordSkillUse`).
- `tools.SkillTool` exposes `NAME = "Skill"`, the schema (`skill`, `args`;
  required `skill`), read-only capabilities (mutation `READ`, `readOnly`,
  non-destructive, `needsApproval = false`, `alwaysAsk = false`,
  `risk = LOW`, scheduler `READ`, `io = true`, plan policy `ALLOW`,
  category `system`, `argAliases = {"name": "skill"}`), a **30 s** timeout
  (`TIMEOUT_MS`; timeout returns `timedOut = true`, `ToolErrorCode.TIMEOUT`)
  and `EngineToolAdapter` for `ToolRegistry.register`.
- The default 34-tool surface is intentionally unchanged: `SkillTool` is
  registered only at the UI handoff so existing schema/equality tests and
  tool allowlists stay byte-identical.

## UI handoff (parked) and boundaries

The UI track wires the existing chat/session flow:

1. On normal input preparation, read the session port snapshot
   (`SkillCatalogBridge.openCatalog(context, sessionId, repository)` uses the
   shared registry and filters Minis skills by `SkillRepository`
   enabled/session overrides) and call
   `SkillListingCollector.collect(sessionId, outcome, tools, effectiveEntries = ...)`
   with the session's effective/compacted history entries; persist the
   returned entry before appending it to the model history. After history
   compaction, call `collector.compact(sessionId, keptEntries)` (or pass
   `effectiveEntries` consistently) so cold resume matches the kept segment.
2. Register `SkillTool.EngineToolAdapter(port) { bridge records use }` in the
   tool registry and dispatch `Skill` through `SkillTool.execute(...)`.
3. Keep the existing Skills screen and `SkillRepository` APIs unchanged.
   `openCatalog` blocks while creating/flushing its shared catalog entry, so
   call it off the main thread.

`[НП]`: G2/G3 were not sanctioned; no APK/device/real Android PRoot run was
performed, so `AndroidSkillCatalogWatcher` device timing and PRoot root
permissions are not device-verified. UI/ChatViewModel/slash-menu import is
not wired (backend has no production caller yet). Plugin roots, plugin
skills, `dynamic-workflows` 200k cap, deferred tool surface notice, plugin
variables and marketplace import are out of scope and not implemented. The
legacy `SkillPromptFragment` remains active until the UI handoff. `args` is
accepted for schema compatibility but not interpolated into the skill body.

## Tests

- `SkillCatalogTest` — frontmatter/block scalars/unknown keys, missing
  fields/no-frontmatter name, empty frontmatter as absent, 1024/surrogate
  truncation, disabled canonical paths, path dedupe, root-level + `.system` +
  hidden/excluded/escaped symlink scan, boundary recheck after symlink swap,
  root read/probe failures, root priorities/worktree/guest paths, capped load.
- `SkillCatalogLiveTest` — synchronous initial snapshot, 300 ms tail debounce
  + burst collapse, flush, probe-on-miss, deleted skill not-found, concurrent
  flush/read consistency, cancelled load without flush, late initial scan not
  overwriting refresh, failed initial scan, cancelled flush prompt return with
  background snapshot update, registry sharing and ref-count close,
  cancellation/close-during-flush reference handling.
- `SkillListingTest` — byte-identical first listing, delta add/change/remove/
  restore, over-budget names-only degradation and no re-announce, 20k large
  listing, names-only 20k cap with remaining batches, overlong-row starvation
  guard, 250 desc/`when_to_use` (including empty)/alias formatting,
  legacy/malformed/duplicate entries, compact replay, fingerprint length/hex
  and variable expansion.
- `SkillListingPersistenceTest` — codec roundtrip/malformed decode, JSONL file
  store session isolation/unsafe ids, persist-first cold resume with
  immutable prefix and new-line-only delta, failed append not announced,
  effective entries/compact reset, fail-closed unreadable history, concurrent
  collector atomicity.
- `SkillToolTest` — golden wrapper/base dir/variables/truncation, legacy
  `name`, non-string args rejection, invalid inputs code 1, unknown suggestion
  code 2, generic failure code 3, Levenshtein.
- `SkillCatalogBridgeTest` — Android/PRoot roots and guest paths,
  `SkillRepository.Skill` conversion/enabled filter/boundary, watcher anchor
  boundary/nearest-ancestor cases, watcher create/delete/recreate rebind
  lifecycle, definition/capabilities, legacy alias normalization/preflight,
  success/invalid/unknown/timeout adapter mapping and `EngineToolAdapter`.
- `SkillCatalogBridgeRepositoryTest` — repository snapshot/session overrides,
  fresh lazy/auto-load repository readiness, `recordSkillUse`,
  `openCatalog` shared view with repository enabled/session overrides.
- `ToolPreflightEngineTest` — preflight required/type/whitelist validation;
  alias resolution is covered by `SkillCatalogBridgeTest`.
