//! [P5-context-native] ContextLiveDiet — the Rust twin of
//! `engine/ContextLiveDiet.kt` (P1 in-turn microcompact view).
//!
//! The view keeps the newest `keep_recent_groups` assistant+tool-result groups
//! verbatim; older TOOL bodies longer than `min_chars_to_clear`, not failed
//! and not already a stub become a stub naming the paired call's path (or
//! "re-run only if idempotent" when the call carries no path). The response
//! is an EDIT PLAN (index → new text) plus the Kotlin `View` counters — the
//! loop keeps every other message field, id, role and position untouched, so
//! the plan describes the whole view without copying fat bodies back over JNI.
//!
//! Parity notes:
//!  - every length/limit check is UTF-16 code units (`String.length` in
//!    Kotlin), not Unicode scalars: emoji count as two;
//!  - the paired tool-call arguments are parsed as JSON like
//!    `JSONObject(argsJson)`; `path` falls back to `file_path` then `filePath`
//!    only while blank; the final value is trimmed, must be non-empty,
//!    ≤ 300 UTF-16 units and contain no CR/LF.

use super::json::{self, Json};
use super::ContextError;

pub const DEFAULT_KEEP_RECENT_GROUPS: i32 = 5;
pub const DEFAULT_MIN_CHARS_TO_CLEAR: i32 = 1_500;
pub const MARKER_PREFIX: &str = "[old tool result content cleared";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Role {
    System,
    User,
    Assistant,
    Tool,
}

impl Role {
    pub fn parse(s: &str) -> Option<Role> {
        match s {
            "SYSTEM" => Some(Role::System),
            "USER" => Some(Role::User),
            "ASSISTANT" => Some(Role::Assistant),
            "TOOL" => Some(Role::Tool),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ToolCall {
    pub id: String,
    pub args_json: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Message {
    pub role: Role,
    pub tool_calls: Vec<ToolCall>,
    pub text: String,
    pub tool_call_id: Option<String>,
    pub tool_failed: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Edit {
    pub index: i32,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct View {
    pub groups_total: i32,
    pub groups_kept: i32,
    pub cleared: i32,
    pub kept_old: i32,
    pub result_chars_before: i32,
    pub result_chars_after: i32,
    pub edits: Vec<Edit>,
}

/// UTF-16 code-unit length — Kotlin `String.length`.
fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

fn is_blank(s: &str) -> bool {
    s.chars().all(|c| c.is_whitespace())
}

/// Android org.json `JSONObject.optString(key)`: string as-is, number/boolean
/// coerced with `toString()`, missing or JSON null → "" (probed against
/// org.json 20231013 and Android's libcore semantics).
fn opt_string(obj: &Json, key: &str) -> String {
    match obj.get(key) {
        Some(Json::Str(s)) => s.clone(),
        Some(Json::Num(t)) => t.clone(),
        Some(Json::Bool(b)) => {
            if *b {
                "true".to_string()
            } else {
                "false".to_string()
            }
        }
        _ => String::new(),
    }
}

fn path_from(args_json: &str) -> Option<String> {
    if is_blank(args_json) {
        return None;
    }
    let parsed = json::parse(args_json).ok()?;
    if !matches!(parsed, Json::Obj(_)) {
        return None;
    }
    let mut raw = opt_string(&parsed, "path");
    if is_blank(&raw) {
        raw = opt_string(&parsed, "file_path");
        if is_blank(&raw) {
            raw = opt_string(&parsed, "filePath");
        }
    }
    let path = raw.trim();
    if path.is_empty() || utf16_len(path) > 300 || path.contains('\n') || path.contains('\r') {
        return None;
    }
    Some(path.to_string())
}

/// Build the outbound view. Pure: no clock, no I/O, no mutation.
///
/// Returns `BadInput("keepRecentGroups")` in the one case the Kotlin reference
/// throws `IndexOutOfBoundsException` (`keep <= 0` with at least one group:
/// `groupStarts[groupsTotal - keep]` is out of range) — both sides fail
/// closed, Kotlin by exception, Rust by refusing.
pub fn view(
    messages: &[Message],
    keep_recent_groups: i32,
    min_chars_to_clear: i32,
) -> Result<View, ContextError> {
    let mut group_starts: Vec<usize> = Vec::new();
    for (i, m) in messages.iter().enumerate() {
        if m.role == Role::Assistant && !m.tool_calls.is_empty() {
            group_starts.push(i);
        }
    }
    let groups_total = group_starts.len() as i32;
    let groups_kept = groups_total.min(keep_recent_groups);
    let boundary = if groups_total <= keep_recent_groups {
        0usize
    } else {
        let idx = groups_total - keep_recent_groups;
        if idx < 0 || idx as usize >= group_starts.len() {
            return Err(ContextError::BadInput("keepRecentGroups"));
        }
        group_starts[idx as usize]
    };

    let mut args_by_id: std::collections::HashMap<&str, &str> = std::collections::HashMap::new();
    for m in messages {
        for call in &m.tool_calls {
            args_by_id.insert(call.id.as_str(), call.args_json.as_str());
        }
    }

    let mut cleared = 0i32;
    let mut kept_old = 0i32;
    let mut before = 0i32;
    let mut after = 0i32;
    let mut edits: Vec<Edit> = Vec::new();
    for (idx, m) in messages.iter().enumerate() {
        if m.role != Role::Tool {
            continue;
        }
        let n = i32::try_from(utf16_len(&m.text)).map_err(|_| ContextError::BadInput("tool text length"))?;
        before = before.wrapping_add(n);
        let clearable = idx < boundary
            && !m.tool_failed
            && n > min_chars_to_clear
            && !m.text.starts_with(MARKER_PREFIX);
        if clearable {
            let path = m
                .tool_call_id
                .as_deref()
                .and_then(|id| args_by_id.get(id).copied())
                .and_then(path_from);
            let stub = match path {
                Some(p) => format!("{MARKER_PREFIX} — {n} chars; re-read {p}]"),
                None => format!("{MARKER_PREFIX} — {n} chars; re-run only if idempotent]"),
            };
            let stub_len = i32::try_from(utf16_len(&stub)).map_err(|_| ContextError::BadInput("stub length"))?;
            cleared += 1;
            after = after.wrapping_add(stub_len);
            edits.push(Edit {
                index: i32::try_from(idx).map_err(|_| ContextError::BadInput("message index"))?,
                text: stub,
            });
        } else {
            if idx < boundary {
                kept_old += 1;
            }
            after = after.wrapping_add(n);
        }
    }

    Ok(View {
        groups_total,
        groups_kept,
        cleared,
        kept_old,
        result_chars_before: before,
        result_chars_after: after,
        edits,
    })
}
