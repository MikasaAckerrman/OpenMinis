# User Markdown commands and external import (P-53)

[P-53] adds the backend/service for user-defined Markdown slash commands and
external-agent command import. It is code-only (JVM/static, no G2/G3): the UI
menu, slash dispatch and import screen are parked for the UI track (handoff at
the end). The built-in nine slash commands and the skills subsystem are not
changed.

## Discovery roots and Android/PRoot mapping

`CustomCommandRoots` mirrors the ZCode root order: user roots first, then
project roots from the working directory up to the git worktree root (or just
the working directory when no `.git` ancestor exists). `.zcode` is scanned
before `.agents` at each level; first root wins on duplicate names.

| Guest path (PRoot) | Host path (Android app) | Scope / source |
|---|---|---|
| `~/.zcode/commands` | `<rootfs>/root/.zcode/commands` | `user` / `zcode` |
| `~/.agents/commands` | `<rootfs>/root/.agents/commands` | `user` / `agents` |
| `/var/minis/workspace/.zcode/commands` | `<workspace>/.zcode/commands` | `project` / `zcode` |
| `/var/minis/workspace/.agents/commands` | `<workspace>/.agents/commands` | `project` / `agents` |

- `<rootfs>` is `<filesDir>/alpine-rootfs`; PRoot `HOME` is `/root`.
- `<workspace>` is the graph-run shared workspace override
  (`AgentWorkspaceStore.get(sessionId)`) when present, otherwise
  `<filesDir>/minis-sessions/<sessionId>/workspace` (the same directory bound
  to `/var/minis/workspace` by `ExecutionCoordinator`).
- Priorities start at 10 for user `.zcode`, 20 for user `.agents`, 30 for
  project `.zcode`, 40 for project `.agents`, increasing by 10 per ancestor.
- `CustomCommands.rootsFor(rootfsRoot, workspace)` is the pure mapping helper;
  `CustomCommands.roots(context, sessionId)` is the Android adapter.

## Discovery and parsing

- Files: `.md` (case-insensitive), recursive scan to depth 12; symlinked
  files/directories are followed during discovery and dangling links are
  skipped. Android/PRoot roots bind `boundaryPath` to the mapped guest home or
  project directory: a symlink whose canonical target escapes that boundary is
  skipped, so a command cannot read host files outside the sandbox. Imported
  relative symlinks inside the same home/workspace remain discoverable.
  Non-directory and missing roots yield no commands.
- Name: relative path without `.md`, separators joined with `:` and
  lowercased (`review/Code.md` -> `review:code`). Must match
  `^[a-z0-9][a-z0-9_:-]{0,63}$`; invalid names are skipped with an error
  diagnostic.
- Load limit: 100 000 bytes (`MAX_COMMAND_BYTES`). `load` returns
  `bytesRead`, `sizeBytes` and `truncated`; frontmatter is stripped and body
  trimmed. Discovery parses the command header from the same capped prefix.
- Frontmatter: optional flat `---` block (BOM and CRLF tolerated). Safe keys:
  `description`, `allowed-tools`, `argument-hint`, `disable-noninteractive`,
  `model`, `skills`. Unknown keys and malformed lines produce warnings; the
  command stays available. `description` may be omitted when the body has a
  non-empty first line (leading headings/bullets stripped); otherwise the
  command is skipped with an error diagnostic. Description is capped at 1024
  chars.
- Duplicate names: first root (ascending priority) wins; later duplicates get
  `custom_command_duplicate_name` warning and are excluded.
- Disabled commands: `disabledPaths` is a set of paths (normalized absolute
  paths); matching commands are excluded from discovery/load/resolve. The
  caller owns the config list (`command.<path>.enable=false` semantics).
- Diagnostics use stable ZCode wire codes
  (`custom_command_*`), with `warning`/`error` severity.

## Prompt expansion

`CustomCommandExpander` mirrors the ZCode expansion contract:

- Header:
  `Run custom command /<name>.` on the first line and
  `Command source: <scope>/<source>.` on the second.
- `skills:` preamble when metadata lists skills:
  `Required skills: \`a\`, \`b\`.` followed by
  `Before following the command body, call the Skill tool for \`a\`, \`b\`.`.
- Arguments are trimmed and split with shell-like quoting/escaping (`'...'`,
  `"..."`, `\` escapes even inside quotes; a trailing backslash is kept).
  `$ARGUMENTS` is replaced with the trimmed argument string, then `$1…$N`
  are replaced with positional arguments (missing positions become empty).
  Both mark `usedArgumentsPlaceholder`. If arguments are present and no
  placeholder appears, the body gets `\n\nUser arguments:\n<args>` appended.
- `!`/fenced `!` shell blocks are rewritten into instructions for the model's
  Bash tool **before** argument substitution; nothing is executed by the
  parser, and user argument text cannot become a shell block. The instruction
  names the command file and scope/source as origin. A block using
  plugin/skill-directory variables (`CLAUDE_PLUGIN_*`, `ZCODE_PLUGIN_*`,
  `*_SKILL_DIR`) is replaced with a "was not run" notice because Minis has no
  plugin runtime or skill directory; session/project variables such as
  `$ZCODE_SESSION_ID` and `${CLAUDE_PROJECT_DIR:-.}` stay in the block for the
  Bash tool.
- `allowed-tools`, `model`, `disable-noninteractive` and `argument-hint` are
  parsed and stored as metadata. Enforcement/display is not wired in P-53
  (matches the ZCode metadata-only contract in this slice).

## Built-in slash compatibility

`CustomCommandContract.BUILTIN_SLASH_NAMES` is the set of the nine built-in
Minis slash ids (`clear`, `compact`, `export-compact`, `import-compact`,
`compact-level`, `memory`, `thinking`, `plan`, `edit`). `resolve` never
expands a custom command with one of these names even when a same-named file
exists, so built-ins are never shadowed. The catalog does not inspect or
mutate `SkillRepository`; the UI handoff must pass currently enabled skill
names in `reservedNames` so existing `/skill` typing aid keeps working.

## External-agent import

`ExternalCommandImporter` scans only `.md` command files from the external
agent command roots listed in
`docs/external-agent-commands-import.md` (relative to the mapped user home
`<rootfs>/root` or `<workspace>`):

| Agent id | User root (relative) | Project root (relative) |
|---|---|---|
| `claudeCode` | `.claude/commands` | `.claude/commands` |
| `codexCli` | `.codex/commands` | `.codex/commands` |
| `openCode` | `.config/opencode/commands` | `.opencode/commands` |
| `openClaw` | `.openclaw/commands` | `commands` |
| `augment` | `.augment/commands` | `.augment/commands` |
| `continue` | `.continue/commands` | `.continue/commands` |
| `goose` | `.config/goose/commands` | `.goose/commands` |
| `qwenCode` | `.qwen/commands` | `.qwen/commands` |
| `qode` | `.qoder/commands` | `.qoder/commands` |
| `qodeCn` | `.qoder-cn/commands` | `.qoder/commands` (deduplicated, see below) |
| `windsurf` | `.codeium/windsurf/commands` | `.windsurf/commands` |
| `trae` | `.trae/commands` | `.trae/commands` |
| `kiroCli` | `.kiro/commands` | `.kiro/commands` |
| `roo` | `.roo/commands` | `.roo/commands` |
| `codeBuddy` | `.codebuddy/commands` | `.codebuddy/commands` |

- Targets: Global (user) imports go to `<rootfs>/root/.zcode/commands`;
  Project imports go to `<workspace>/.zcode/commands` (unavailable when the
  project workspace is missing).
- Source roots are deduplicated by normalized path, keeping the first agent in
  the order above (matching ZCode `settings-sync` `seenSourcePaths`): the
  shared project path `.qoder/commands` is scanned once for `qode`, and the
  duplicate `qodeCn` project root is skipped. `importAll` defensively applies
  the same deduplication to manually supplied roots.
- Only `.md` files are imported; hidden files/directories are skipped; the
  relative hierarchy is preserved (`review/code.md` -> `review/code.md`).
- `COPY` copies bytes. `SYMLINK` creates a **relative** symbolic link to the
  source file so the link resolves both on the host and inside the PRoot
  rootfs bind. Symlinks are only created when the source root has the same
  scope as the target and the canonical source path stays inside the target
  boundary (`<rootfs>/root` for Global, `<workspace>` for Project); otherwise
  the item is skipped with `crossScopeSymlink` or `outsideTargetBoundary` and
  no target is created. Use `COPY` for cross-scope imports. No overwrite: an
  existing target path is skipped with `targetExists`; an existing target
  command name (same canonical relative name, e.g. `review/code.md` vs an
  existing `review:code.md`) is skipped with `sameNameExists`. Later agents in
  the same import lose name collisions to the first imported file.
- Missing/empty source roots produce no items; skills, MCP servers, plugins
  and plugin marketplaces are never scanned or imported.

## API surface

- `engine.CustomCommandCatalog`: `discover(roots, disabledPaths)`,
  `load(name, roots, disabledPaths, maxBytes)`,
  `resolve(input, roots, reservedNames, disabledPaths, maxBytes)`.
- `engine.CustomCommandExpander`: `parseInvocation`, `splitArguments`,
  `handOffShellBlocks`, `expand`.
- `engine.ExternalCommandImporter`: `sourceRoots`, `scanMarkdownFiles`,
  `importAll(sourceRoots, targetRoot, targetScope, targetBoundary, mode)`.
- `tools.CustomCommands` (Android/PRoot adapter): `rootsFor`, `sourceRootsFor`,
  `targetRootFor`, `targetBoundaryFor`, `workspaceDirectoryFor`, plus
  context/session-scoped `roots`, `discover`, `load`, `resolve`, `sourceRoots`,
  `targetRoot`, `importExternal`. Session ids are validated (no
  separators/`..`/control chars) before building a workspace path.

## UI handoff (parked) and boundaries

UI integration is intentionally not part of P-53: the slash menu rows, input
dispatch for unknown `/name` commands, the import menu (source/target scope
and copy/symlink mode selectors), and display of `argument-hint`/metadata are
left to the UI track. When wiring UI, call `CustomCommands.resolve` with
`reservedNames = BUILTIN_SLASH_NAMES + enabledSkillNames`, and use
`CustomCommands.importExternal` behind the import screen. `[НП]`: G2/G3 were
not sanctioned; no APK/device/real Android PRoot run was performed; plugin
variables and plugin/marketplace import are not implemented.

## Tests

- `CustomCommandConfigTest` — discovery roots/priority, depth 12, names,
  frontmatter, diagnostics, duplicate/disabled, 100 000 B truncation, symlinks.
- `CustomCommandExpansionTest` — golden header/skills preamble/arguments,
  positional fallback, quoting, shell-block hand-off and held-back variables,
  invocation parsing and reserved-name resolve.
- `ExternalCommandImportTest` — agent source table, source-path deduplication,
  hierarchy, hidden/non-md skip, copy/symlink (relative link), target/name
  skips, cross-agent conflict, cross-scope/outside-boundary symlink skips,
  missing roots.
- `CustomCommandsPathTest` — Android/PRoot host-path mapping and session-id
  validation.
- `CustomCommandCompatibilityTest` — built-in nine slash ids and skill prompt
  fragment compatibility.
