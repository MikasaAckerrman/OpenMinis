# Executable hooks 2.0 — P-52

Status: 27.12.2026 — **code-only** change (JVM/static). No device/G2 run, no
APK built or installed (G3), and `ui/**`, `browser/**`, `src/ios/**`,
`AndroidManifest.xml` and protected paths were not changed. The UI hooks
editor and the UI permission broker wiring remain parked/handoff; see §7.

## 1. Configuration

`hooks.json` keeps the P-26 `rules[]` contract and adds the executable
section at the same root (ZCode-shaped keys). Both sections can coexist in
one file and share one SHA-256 digest/trust lifecycle.

```json
{
  "rules": [
    {"tool": "shell_execute", "match": "rm -rf", "action": "block", "message": "no"}
  ],
  "enabled": true,
  "timeoutMs": 60000,
  "maxOutputBytes": 32768,
  "events": {
    "PreToolUse": [
      {
        "matcher": "shell_execute|file_write",
        "hooks": [
          {
            "type": "process",
            "command": "/var/minis/.config/hooks/guard",
            "args": ["--strict"],
            "timeoutMs": 5000,
            "onError": "deny",
            "statusMessage": "guarding"
          },
          {
            "type": "command",
            "command": "sh /var/minis/.config/hooks/check.sh",
            "timeout": 10,
            "shell": "/bin/sh"
          }
        ]
      }
    ]
  }
}
```

Rules:

- `rules[]` is the legacy P-26 format, unchanged (`pre`/`post`/`stop`,
  `warn`/`block`, `message`). A file with only `rules` behaves exactly as
  before.
- Executable hooks are **disabled by default** (`"enabled": false`). A file
  with `events` and no `rules` is valid.
- Exactly seven event names are accepted: `SessionStart`,
  `UserPromptSubmit`, `PreToolUse`, `PermissionRequest`, `PostToolUse`,
  `PostToolUseFailure`, `Stop`. Unknown names, invalid regex, bad types and
  out-of-range numbers make the whole ruleset `Broken` (fail-closed).
- Hook types are only `process` (argv: `command` + `args[]`, no shell
  interpolation) and `command` (shell string). `prompt`, `agent`, `http`
  and `async: true` are rejected — they are not part of the contract.
- `matcher`: omitted/`*` matches all; `a|b|c` (letters/digits/`_`) matches
  exact alternatives; any other string is a regex. `SessionStart` matches
  its `source`; tool events match the tool name (including canonical
  aliases); other events only match wildcard matchers.
- `timeout` is seconds, `timeoutMs` is milliseconds; per-hook value overrides
  the root default. Range: 1 ms … 600 000 ms. Root `timeoutMs` default is
  60 000 ms.
- `maxOutputBytes` (root, default 32 768, max 1 048 576) caps stdout and
  stderr bytes read from one hook process. Stderr previews and every
  hook-originated text are capped at 4 000 chars.
- `onError` is `allow` or `deny`; **default is `allow`** (ZCode parity: only
  an explicit `onError: deny` turns a PreToolUse failure into a deny). On
  `PreToolUse` a failed/timed-out/invalid-output hook with `onError: deny`
  refuses the tool with
  `PreToolUse hook failed and its onError is "deny": …`. `onError: allow`
  (or omitted) records a diagnostic and continues. For other events a
  failure is a diagnostic only (the legacy ruleset boundary still governs
  them).
- `shell` is only valid for `command` hooks and only accepts the whitelist
  `/bin/sh`, `/usr/bin/sh`, `/bin/ash`, `/usr/bin/ash`; `true` means the
  default `/bin/sh`. `args` is only valid for `process` hooks.
- Limits: 256 hooks total, 64 matchers per event, 256 args per hook, 8 192
  chars per command/arg, 2 000 chars status message.

## 2. Events and stdin JSON

Every hook receives one JSON object line on stdin with camelCase fields and
snake_case aliases (`hookEventName`/`hook_event_name`, `sessionId`/
`session_id`, `toolName`/`tool_name`, `toolInput`/`tool_input`,
`toolCallId`/`tool_use_id`, `error_details`, `is_interrupt`,
`stop_hook_active`, `additional_context`). Common fields: `cwd`
(`/var/minis/workspace`), `mode`/`permission_mode` (`plan`/`edit`/`auto`),
`timestamp`, optional `turnId`, `traceId`, `model`, `agentName`/`agent_type`.

| Event | Event-specific input | Where wired / effect |
|---|---|---|
| `SessionStart` | `source` (`startup`/`resume`; matcher value), `model` | `EngineAgentLoop.runTurn` via `EngineHookBridge`: fires once per session per runtime (source `startup` for empty history, else `resume`); `additionalContext` becomes a `[hook_context]` USER message before the first model request; `continue:false`/exit 2 blocks the turn **before** `UserPromptSubmit` runs |
| `UserPromptSubmit` | `prompt`, `attachmentsSummary?` | `EngineAgentLoop.runTurn` before the first model request; `additionalContext` joins the `[hook_context]` message; `continue:false`/`decision:block`/exit 2 aborts the turn with `AgentEvent.Error(recoverable=false)` and no model request |
| `PreToolUse` | `toolName`, `toolCallId`, `toolInput`, `riskLevel`, `sideEffectScope` | `EngineToolDispatcher` inside the tool gate before `toolExecutor`; `permissionDecision` `allow`/`ask`/`deny`, `updatedInput` re-normalized + re-preflighted, `additionalContext`/`systemMessage` sent separately; deny/exit 2/failure-`deny` blocks with `POLICY_DENIED` without executing; `ask` fails closed with `APPROVAL_REQUIRED` because the engine has no approval broker and must not execute silently |
| `PermissionRequest` | `reason`, `requestId`, `toolName`, `toolInput`, `riskLevel`, `sideEffectScope`, `permissionSuggestions` | `ToolPolicyPipeline.run` on `GateDecision.Ask`: `decision:{behavior:allow|deny}` / `continue:false` / exit 2 → deny or allow; an `updatedInput` without an `allow` decision stays `ApprovalRequired`. An allowed `updatedInput` is re-normalized and re-checked through deny rules and `checkMode`: deny → `POLICY_DENIED`, still-ask → `ApprovalRequired`, allow → executes; the legacy `ToolHookEvaluator` still runs before execution and can block/carry feedback. `systemMessage`/`additionalContext` reach `Allowed.hookMessage`/`hookFeedback` |
| `PostToolUse` | `toolName`, `toolCallId`, `toolInput`, `toolResponse`, `toolResultPreview`, `artifactRefs` | `EngineToolDispatcher` after a successful executor outcome; `additionalContext`/`systemMessage` go to the separate `[hook_context]` message after tool results; exit 2/`continue:false` adds a `hook blocked:` warning there (cannot un-run the tool); tool output is never modified |
| `PostToolUseFailure` | same tool fields + `error:{message,type}`, `isInterrupt` | `EngineToolDispatcher` after a failed outcome; `additionalContext` goes to the separate `[hook_context]` message; `isInterrupt=true` for `INTERRUPTED` |
| `Stop` | `responsePreview`, `responseText`, `stopHookActive`, `toolCallCount` | `EngineHookBridge` at natural finish, merged with legacy STOP rules under `MAX_STOP_CONTINUATIONS=3`; `toolCallCount` counts tool calls executed in the current turn only; `continue:true` or `decision:block` or exit 2 requests continuation (feedback required: `additionalContext` → `systemMessage` → `reason`; empty feedback is ignored with a diagnostic); `stopHookActive` is true on continuations |

`SessionStart`/`UserPromptSubmit` `additionalContext` is capped at 10 000
chars per item. A `PermissionRequest` allow/`updatedInput` executes only
when the re-evaluated call passes deny/mode checks; on the current production
UI path `ChatViewModel` still owns the actual approval dialog (see §7).

## 3. Stdout, exit codes, merging

- **exit 0**: stdout is trimmed. Empty or not starting with `{` means no JSON
  (the text is only a diagnostic). A JSON object is parsed strictly:
  - common: `continue` (bool, default true), `decision`
    (`approve`/`block` or the PermissionRequest object), `reason`,
    `stopReason`, `systemMessage`, `additionalContext`/`additional_context`,
  - `PreToolUse`: `hookSpecificOutput.permissionDecision`
    (`allow`/`ask`/`deny`), `permissionDecisionReason`, `updatedInput`
    (object), `additionalContext`; top-level `decision: approve|block` maps
    to allow/deny,
  - `PermissionRequest`: `hookSpecificOutput.decision` (or top-level
    `decision`) = `{"behavior":"allow"|"deny","updatedInput?":…,
    "message?":…}`; only `behavior`, `message` and `updatedInput` are
    interpreted (`permissionUpdates`/`updatedPermissions`/`interrupt` are
    accepted and ignored — see §7),
  - `systemMessage` is forwarded for `PreToolUse`/`PermissionRequest` too
    (via `HookEventOutcome.systemMessage`), not only blocking/Stop events,
  - `Stop`: `continue:true`, `decision:"block"`, or exit 2 asks for
    continuation; feedback comes from `additionalContext`/`systemMessage`/
    `reason`,
  - a wrong `hookSpecificOutput.hookEventName` or wrong field type is an
    error (failure path / `onError`).
- **exit 2**: block. `PreToolUse`/`PermissionRequest` → deny;
  `UserPromptSubmit` → block the prompt; `Stop` → continue with stderr as
  feedback; `SessionStart`/`PostToolUse*` → blocked warning/diagnostic
  (everything else follows `continue:false`).
- **any other exit, timeout, spawn error or invalid JSON**: failure path;
  `PreToolUse` applies `onError`; other events record a diagnostic.
- **multiple matching hooks** run in declaration order; `PreToolUse` merges
  `deny > ask > allow`, first `updatedInput` wins; `PermissionRequest`
  merges `deny > allow`; additional contexts concatenate.
- Ruleset `Broken`/`Untrusted`, or executable hooks **pending explicit
  trust**, block `PreToolUse`, `PermissionRequest` and `UserPromptSubmit`
  fail-closed (`HookRuntime.boundaryOutcome`); other events only log the
  boundary diagnostic (legacy STOP rules already block Stop in that state).

## 4. Trust, digest and workspace admission

- The single `hooks.json` is read/reloaded exactly as in P-26 (5 s clock,
  SHA-256 of bytes, not mtime:length) by `HookEngine`.
- Legacy `rules[]` keep the P-26 `TrustOnFirstLoad` semantics.
- Executable hooks are stricter: with `TrustOnFirstLoad` they stay
  **pending** (`ExecutableHookSnapshot.pendingTrust=true`, no execution,
  controlling events fail closed) until `ToolHooks.trustCurrentRuleset()`
  (or `HookEngine.trustCurrentRuleset()`) records the current SHA-256
  digest. `HookTrustPolicy.Pinned(digests)` admits only the listed digests;
  `AllowAny` is test/development only.
- When `ToolHooks.configure(context)` runs (deferred `hookConfig` stage), the
  admitted digest is persisted in the app-private
  `filesDir/hooks-trust-v1.txt` (last 32 digests). A changed ruleset digest
  becomes `Untrusted`, disables executable hooks and fails closed until
  re-admitted. A malformed/invalid ruleset is `Broken` and fails closed
  (`ignoreBrokenRules` still degrades legacy rules to a warning; executable
  hooks never run from a broken file).
- `ToolHooks.configure` resolves the Android guest file inside the PRoot
  rootfs (`<rootfs>/var/minis/.config/hooks.json`) and creates the PRoot tmp
  directory; it runs off the main path in `AppDeferredStartup` stage
  `hookConfig`. Before configuration the legacy `/var/minis/.config/hooks.json`
  constant remains for compatibility/tests.

## 5. Process sandbox and redaction

- Production runner `sandbox/PRootHookProcessRunner` executes **both**
  `process` and `command` hooks through `PRootKernel.buildProotCommand`
  (`proot -r <rootfs> … /bin/sh -c <command>`), never on the Android host
  shell. `process` argv is shell-quoted one argument at a time
  (`HookShellCommand.quote`; single quotes escaped as `'"'"'`); `command`
  is passed to the guest `/bin/sh -c` (or the whitelisted `shell`). NUL bytes
  are rejected.
- If PRoot is not booted the hook returns an error result
  (`PRoot sandbox is not ready`) and the event's `onError` applies (explicit
  `PreToolUse` `onError: deny` blocks; the default `allow` records a
  diagnostic and continues).
- Environment is cleared and rebuilt from a safe base (`PATH`, `HOME=/root`,
  `TERM=dumb`, `LANG=C.UTF-8`, `TZ`, PRoot loader/tmp paths) plus session
  identifiers (`CLAUDE_CODE_SESSION_ID`, `CLAUDE_SESSION_ID`,
  `ZCODE_SESSION_ID`, `CLAUDE_PROJECT_DIR`, `ZCODE_PROJECT_DIR`,
  `MINIS_HOOK_EVENT`); no app environment/secret is inherited.
- Per-hook timeout (`waitFor` + `destroyForcibly`) and byte-capped
  stdout/stderr readers prevent unbounded output/memory. Coroutine
  cancellation also destroys the hook process immediately (and joins its
  reader/writer threads), so a cancelled turn leaves no process behind.
- Redaction: every hook-originated string (`reason`,
  `permissionDecisionReason`, `message`, `additionalContext`,
  `systemMessage`, stderr previews, diagnostics) goes through
  `SecretRedaction.mask` before it reaches feedback, context, logs or the
  model. Hook stdin is also built from the event payload (including
  `toolInput`/`toolResponse`/`prompt`) and masked with `SecretRedaction.mask`
  before dispatch: credentials become `***` while the JSON stays valid.
  `updatedInput` (tool arguments) is validated and forwarded as the tool
  call, not masked; hook payloads are never logged.
- Additional-context channels: `SessionStart`/`UserPromptSubmit` →
  `[hook_context]` USER message before the first model request;
  `PreToolUse`/`PostToolUse`/`PostToolUseFailure` → `ToolOutcome.hookContexts`
  (never concatenated into the tool result), emitted as a separate
  `[hook_context]` USER message after the TOOL messages of the round;
  `Stop` → continuation prompt feedback. `HookFeedbackCap` bounds
  `ToolPolicyPipeline` permission feedback.

## 6. Tests (`[ИЗМ]`)

- `engine/HookConfigTest` (11): all seven events + process/command parsing,
  matcher wildcard/alternatives/regex, legacy-rules compatibility,
  prompt/agent/http rejection, unknown event/invalid regex/bad
  timeout/async/shell/args fail-closed, `onError` default allow/explicit deny,
  disabled config needs no trust, explicit trust + fail-closed change,
  persistent trust store across engines, pinned digest, allow-any.
- `engine/HookRuntimeTest` (19): SessionStart protocol/once-per-runtime/
  forgetSession, UserPromptSubmit exit 2 and `continue:false`, PreToolUse
  allow/ask/deny/updatedInput/additionalContext/exit 2/onError/timeout/
  invalid JSON/plain stdout/nonzero-exit/matcher alternatives+regex/merge
  priority, PermissionRequest allow+modify/deny, PostToolUse and
  PostToolUseFailure event fields, Stop continuation/empty-feedback/decision
  block/exit 2, disabled/untrusted/pending/broken fail-closed, redaction of
  stdin/stderr/output/diagnostics, timeout/maxOutput/env/cwd/stdin/command-
  shell request shape, `systemMessage` parsing for PreToolUse and
  PermissionRequest.
- `engine/EngineHooksIntegrationTest` (16): PreToolUse deny (with separate
  context) prevents executor and reports `POLICY_DENIED`; updatedInput reaches
  the executor and Pre/Post hook context (including `systemMessage`) travels
  in a separate `[hook_context]` message (never in tool output); PreToolUse
  `ask` fails closed with `APPROVAL_REQUIRED` and keeps context; invalid
  updatedInput is rejected before the executor and keeps context;
  PostToolUseFailure receives error fields and separate context;
  UserPromptSubmit block fails before any model request; SessionStart context
  appears once; a blocking SessionStart skips UserPromptSubmit; Stop hook
  continues with feedback, sets `stopHookActive` and receives the current
  turn's `toolCallCount` only; ToolPolicyPipeline PermissionRequest allow,
  deny, no-hook `ApprovalRequired`, allow+modified execution, updatedInput
  re-check (deny rule and still-ask fail closed), legacy hook block/feedback
  after allow, `systemMessage` reaching `Allowed.hookMessage`, and
  updatedInput without an allow decision staying `ApprovalRequired`.
- `sandbox/PRootHookProcessRunnerTest` (11): stdin/stdout round-trip, process
  argv quoting with embedded quotes, session env, timeout kill, coroutine
  cancellation kill, `maxOutputBytes` cap, not-ready fail-closed, build
  failure, shell override, quote/build unit pins, NUL rejection.
- Existing `HookEngineTest`, `StopHookPolicyTest`, `EngineStopHookTest`
  remain green (legacy rules compatibility); `StartupSourceGuardTest`
  asserts the deferred `hookConfig` stage.

## 7. Handoff / `[НП]`

- **UI/handoff:** `ui/**` is untouched. The hooks editor UI, trust review UI
  and the production `ChatViewModel` permission broker calling
  `ToolPolicyPipeline`/`HookRuntime.permissionRequest` remain for the UI
  track (the engine runtime and `ToolPolicyPipeline` are ready; current
  production permission prompt still runs inside `ChatViewModel`).
  `ChatViewModel` keeps its legacy `ToolHooks.evaluate`/`evaluatePost` calls
  unchanged, so legacy `rules[]` keep working; executable hooks run in the
  engine path around them.
- **No G2/G3:** no device run, no APK build/install; no startup, CPU, memory
  or battery claim. `PRootHookProcessRunner` was exercised in JVM with an
  injected host argv builder; the real Android PRoot path is static/documented
  `[НП]`.
- `transcript_path` is not emitted (Minis has no JSONL transcript); hooks
  receive the event payload and `responseText` instead.
- `PermissionRequest` `permissionUpdates`/`updatedPermissions` (project rule
  persistence) and deny `interrupt` are not implemented/propagated in P-52:
  the parser accepts them without failing but ignores them; there is no
  permission-rules persistence or interrupt channel in the parked UI broker
  (`[НП]`).
- `async` hooks, plugin hooks and project-level config discovery beyond the
  single rootfs `hooks.json` are not implemented.
- `WORKER-ERRORS.md` №9/№10 (and P-48 observations №13–№16) are outside
  P-52 scope and remain as recorded.
