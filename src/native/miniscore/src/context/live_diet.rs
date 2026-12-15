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
//!  - the request is METADATA ONLY: Kotlin sends `textLen`, `isStub`,
//!    `toolFailed`, `hasToolCalls` and the paired call's path candidate
//!    already resolved by `ContextLiveDiet.pathFrom` (org.json lenient).
//!    Rust never sees tool bodies or `argsJson` and does no argument JSON
//!    parsing, so parity for single-quoted / trailing-comma args JSON is
//!    guaranteed by construction; `path` must be non-empty, ≤ 300 UTF-16
//!    units and contain no CR/LF (validated at the protocol boundary).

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
pub struct Message {
    pub role: Role,
    pub has_tool_calls: bool,
    pub text_len: i32,
    pub is_stub: bool,
    pub tool_failed: bool,
    pub path: Option<String>,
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
        if m.role == Role::Assistant && m.has_tool_calls {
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

    let mut cleared = 0i32;
    let mut kept_old = 0i32;
    let mut before = 0i32;
    let mut after = 0i32;
    let mut edits: Vec<Edit> = Vec::new();
    for (idx, m) in messages.iter().enumerate() {
        if m.role != Role::Tool {
            continue;
        }
        if m.text_len < 0 {
            return Err(ContextError::BadInput("textLen"));
        }
        let n = m.text_len;
        before = before.wrapping_add(n);
        let clearable = idx < boundary
            && !m.tool_failed
            && n > min_chars_to_clear
            && !m.is_stub;
        if clearable {
            let stub = match m.path.as_deref() {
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
