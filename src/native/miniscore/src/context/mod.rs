//! [P5-context-native] The pure context kernel of `miniscore`: the Rust twins
//! of Kotlin's `TokenEstimator`, `ContextWindowBudget`, `ContextPolicy`,
//! `ContextLiveDiet` and `ImageCountDiet`.
//!
//! Everything here is pure: no Android types, no shared state, no clock, no
//! network, no agent loop. The agent loop / UI / providers / tools stay in
//! Kotlin; this module only answers the pure questions:
//!
//!   op 1  ESTIMATE    chars -> tokens (3.5 chars/token, ceil)
//!   op 2  BUDGET      window/maxOutput -> reserve, working threshold T
//!   op 3  POLICY      window/maxOutput/estimate -> tier fields + checks
//!   op 4  LIVE_DIET   messages -> counters + edit plan (old tool results)
//!   op 5  IMAGE_DIET  message part lengths -> counters + edit plan (old images)
//!
//! ## Protocol
//!
//! One call = one UTF-8 JSON request document -> one canonical UTF-8 JSON
//! response document. Canonical means: fixed key order (shown below), no
//! whitespace, minimal escaping (see `json.rs`). Kotlin `ContextCodec` builds
//! the identical bytes for the shadow compare; the shared parity vectors live
//! in `src/shared/context/context_vectors.json`.
//!
//!   ESTIMATE   {"chars":i64}
//!        ->    {"tokens":i32}
//!
//!   BUDGET     {"window":i32,"maxOutputTokens":i32}
//!        ->    {"reserve":i32,"threshold":i32}
//!
//!   POLICY     {"contextWindow":i32,"maxOutputTokens":i32,"estimatedTokens":i32}
//!        ->    {"offloadThreshold":i32,"offloadTarget":i32,
//!               "compactThreshold":i32,"autoCompactThreshold":i32,
//!               "exhaustedOnly":bool,"manualCompactAllowed":bool,
//!               "check":"OK|NEEDS_COMPACT|EXHAUSTED",
//!               "checkWarning":"OK|NEEDS_COMPACT|EXHAUSTED",
//!               "shouldOffload":bool}
//!
//!   LIVE_DIET  {"keepRecentGroups":i32,"minCharsToClear":i32,
//!               "messages":[
//!                 {"role":"SYSTEM|USER|ASSISTANT|TOOL"},
//!                 {"role":"ASSISTANT","hasToolCalls":true},
//!                 {"role":"TOOL","textLen":i32,"isStub":bool,
//!                  "toolFailed":bool,"path":s|null}
//!               ]}
//!        ->    {"groupsTotal":i32,"groupsKept":i32,"cleared":i32,
//!               "keptOld":i32,"resultCharsBefore":i32,
//!               "resultCharsAfter":i32,"charsSaved":i32,
//!               "edits":[{"index":i32,"text":s}]}
//!
//! LIVE_DIET is METADATA ONLY: tool bodies and `argsJson` never cross JNI.
//! `textLen`/`isStub`/`toolFailed` summarise the TOOL message; `path` is the
//! paired call's candidate already resolved in Kotlin by the same
//! org.json-lenient oracle the reference uses (`ContextLiveDiet.pathFrom`),
//! so Rust does no args parsing.
//!
//!   IMAGE_DIET {"keepRecentImages":i32,"currentImageCount":i32,
//!               "messages":[{"contentParts":[
//!                 {"kind":"TEXT"|"TOOL_USE"},
//!                 {"kind":"IMAGE_DATA","dataLen":i32,"linuxPath":s|null},
//!                 {"kind":"TOOL_RESULT","hasImage":bool
//!                    [,"imageDataLen":i32,"imageLinuxPath":s|null]}
//!               ]}]}
//!        ->    {"imagesTotal":i32,"imagesKept":i32,"imagesElided":i32,
//!               "currentImagesKept":i32,"bytesElided":i32,
//!               "edits":[{"msg":i32,"part":i32,
//!                         "kind":"IMAGE_DATA"|"TOOL_RESULT",
//!                         "bytes":i32,"placeholder":s}]}
//!
//! The two diet responses are EDIT PLANS, not full message copies: Kotlin
//! already holds the messages and applies `text` / `placeholder` to the named
//! slots, so fat tool bodies and image bytes never cross JNI in either
//! direction. Every field the plan does not mention is preserved by
//! construction on the Kotlin side (same instance, same id/role/position).
//!
//! Failure contract: malformed UTF-8, malformed JSON, unknown op or a bad
//! field returns `Err`; the JNI glue turns that into `null` and Kotlin keeps
//! the legacy path (correctness is delegated, never assumed).

mod budget;
mod image_diet;
pub(crate) mod json;
mod live_diet;
mod protocol;

pub use budget::{
    estimate_of_chars, policy_for_context_window, reserve_tokens, threshold, CheckResult,
    ContextPolicy, CHARS_PER_TOKEN, COMPACT_BUFFER_TOKENS, DEFAULT_MAX_OUTPUT_TOKENS,
    MIN_RESERVE_TOKENS,
};
pub use image_diet::{
    placeholder as image_placeholder, DEFAULT_KEEP_RECENT_IMAGES as IMAGE_DEFAULT_KEEP_RECENT,
    MARKER_PREFIX as IMAGE_MARKER_PREFIX,
};
pub use live_diet::{
    DEFAULT_KEEP_RECENT_GROUPS, DEFAULT_MIN_CHARS_TO_CLEAR, MARKER_PREFIX as LIVE_MARKER_PREFIX,
};

pub const OP_ESTIMATE: i32 = 1;
pub const OP_BUDGET: i32 = 2;
pub const OP_POLICY: i32 = 3;
pub const OP_LIVE_DIET: i32 = 4;
pub const OP_IMAGE_DIET: i32 = 5;

#[derive(Debug, PartialEq, Eq)]
pub enum ContextError {
    BadUtf8,
    BadJson,
    BadInput(&'static str),
    BadOp(i32),
}

/// Run one context operation over the JSON protocol.
pub fn run(op: i32, input: &[u8]) -> Result<Vec<u8>, ContextError> {
    let text = std::str::from_utf8(input).map_err(|_| ContextError::BadUtf8)?;
    let root = json::parse(text).map_err(|_| ContextError::BadJson)?;
    protocol::dispatch(op, &root)
}
