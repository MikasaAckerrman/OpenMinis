# Architecture policy (P-03)

Adapted to Minis' single `:app` Kotlin module, not copied from ZCode. The
source of truth is [`config/architecture/policy.json`](../../config/architecture/policy.json);
legacy debt is frozen in
[`config/architecture/baseline.json`](../../config/architecture/baseline.json).
The checker is `scripts/check_architecture.py` (stdlib only, read-only).

## Layers

| Rank | Layer | Top-level packages under `com.openminis.app` |
|---|---|---|
| 0 | `common` | `shared`, `util`, `logging`, `i18n`, `crash` |
| 1 | `data` | `data` |
| 2 | `core` | `accessibility`, `agent`, `auth`, `browser`, `config`, `daemon`, `debug`, `deeplink`, `diagnostics`, `engine`, `feedback`, `mcp`, `memory`, `nativecore`, `network`, `notification`, `offload`, `power`, `provider`, `sandbox`, `scheduled`, `service`, `share`, `speech`, `terminal`, `tools`, `translate`, `webapp` |
| 3 | `entry` | root `com.openminis.app` (`MainActivity`, `MinisApp`) and `ui` |

A layer may import itself or any lower rank (lower number). Upward imports
(e.g. `data -> core`, `core -> ui`, `common -> data`) are violations.

## Rules (5)

1. **`unmanaged-package`** — every file package must belong to a policy layer;
   new top-level packages must be declared in the policy.
2. **`layer-direction`** — no imports from a lower layer to a higher layer.
3. **`deep-import`** — a cross-domain import may enter at most the first
   subpackage of another top-level domain (`com.openminis.app.<domain>.<sub>`);
   anything nested deeper is an implementation detail. Same-domain imports are
   not restricted.
4. **`cycles`** — the file-level import graph (resolved through top-level
   declarations; wildcard/missing symbols fall back to package edges) must not
   add a new strongly connected component. Existing cycles are listed whole in
   the ledger.
5. **`max-file-lines`** — limit 800 lines. Pre-existing larger files sit in the
   ledger with their current line count as a hard ratchet ceiling (soft legacy
   debt: edits may shrink, never grow); a new file above 800 lines fails.

Generated `com.openminis.app.R` / `BuildConfig` imports are ignored (via
`ignore_imports`). Test sources, fixtures and scripts are outside this graph.

An internal import under `com.openminis.app` that does not resolve to a known
scanned package (including an unknown intermediate package segment) fails the
gate as `unresolved-import`; it is never silently skipped. Package-level
fallbacks where the package exists but the exact symbol was not indexed are
reported as `fallback_imports` in `--json`.

## Ledger and changed closure

Baseline exceptions are individual records (`id`, `rule`, `paths`, `reason`,
`expires`, plus `max_count`/`max_lines` for count/size rules). The gate fails
on any new violation, any growth, malformed records, or expired exceptions.
Shrinking is welcome; remove fixed exceptions with a reviewed update.

```bash
# gate (CI)
python3 scripts/check_architecture.py --baseline config/architecture/baseline.json

# report changed files + reverse dependency closure
python3 scripts/check_architecture.py --baseline config/architecture/baseline.json \
  --changed-from <git-rev> --json

# full baseline update (review the diff!)
python3 scripts/check_architecture.py --write-baseline config/architecture/baseline.json

# scoped update: recompute exceptions intersecting the changed closure,
# preserve entries outside the closure verbatim
python3 scripts/check_architecture.py --write-baseline config/architecture/baseline.json \
  --changed-from <git-rev>
```

No auto-refactor is performed: legacy files, UI and browser code are not
rewritten by this gate. Gate regression tests live in `scripts/tests/` and run
`python3 -m unittest discover -s scripts/tests -v`.
