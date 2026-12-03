//! [W3-A1] Golden pins for the SSE scanner: the shapes OpenAIProvider actually
//! consumes + fallback triggers for everything else.
//!
//! NOTE on fixtures: raw strings (r#"..."#) keep backslashes VERBATIM, so
//! `\n` inside a fixture is the two-char JSON escape, and `\"` is the JSON
//! escaped-quote — exactly what the wire carries. No Rust-level escaping.

use super::sse::*;

#[test]
fn chat_text_delta() {
    let ev = parse_event(r#"{"id":"x","choices":[{"index":0,"delta":{"content":"Привет"},"finish_reason":null}]}"#);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.content.as_deref(), Some("Привет"));
    assert!(ev.tool_calls.is_empty());
    assert!(ev.finish_reason.is_none());
}

#[test]
fn chat_role_and_reasoning_keys() {
    let ev = parse_event(r#"{"choices":[{"delta":{"role":"assistant","reasoning_content":"думаю..."}}]}"#);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.role.as_deref(), Some("assistant"));
    assert_eq!(ev.reasoning.as_deref(), Some("думаю..."));
}

#[test]
fn tool_call_delta_with_raw_args_chunk() {
    // JSON text of arguments value: {"pa  (the inner quote is ESCAPED on the
    // wire: \" — the raw chunk must keep that backslash verbatim).
    let ev = parse_event(
        r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"file_read","arguments":"{\"pa"}}]}}]}"#,
    );
    assert!(!ev.fallback_needed, "fixture is valid JSON; scanner must handle it");
    assert_eq!(ev.tool_calls.len(), 1);
    let tc = &ev.tool_calls[0];
    assert_eq!(tc.index, Some(0));
    assert_eq!(tc.id.as_deref(), Some("call_1"));
    assert_eq!(tc.name.as_deref(), Some("file_read"));
    assert_eq!(tc.args_chunk.as_deref(), Some(r#"{\"pa"#));
}

#[test]
fn finish_reason_and_usage() {
    let ev = parse_event(r#"{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"total_tokens":42}}"#);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.finish_reason.as_deref(), Some("stop"));
    assert!(ev.has_usage);
}

#[test]
fn responses_typed_delta_string() {
    let ev = parse_event(r#"{"type":"response.output_text.delta","delta":"text chunk"}"#);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.kind, Kind::ResponsesTyped);
    assert_eq!(ev.content.as_deref(), Some("text chunk"));
}

#[test]
fn done_marker() {
    let ev = parse_event("[DONE]");
    assert_eq!(ev.kind, Kind::DoneMarker);
    assert!(!ev.fallback_needed);
}

#[test]
fn escapes_decode_and_surrogate_pairs() {
    // a<LF>b<QUOTE>q<BACKSLASH>slash<EMOJI> — decoded; 😀 rides as raw UTF-8.
    let ev = parse_event(r#"{"choices":[{"delta":{"content":"a\nb\"q\\slash 😀"}}]}"#);
    assert!(!ev.fallback_needed, "escapes test: fixture must be complete JSON");
    assert_eq!(ev.content.as_deref(), Some("a\nb\"q\\slash 😀"));
}

#[test]
fn unknown_shape_is_scanned_without_garbage() {
    let ev = parse_event(r#"{"weird":{"nested":[1,2,{"x":3}]}}"#);
    assert!(!ev.fallback_needed);
    assert!(ev.content.is_none() && ev.tool_calls.is_empty());
}

#[test]
fn malformed_triggers_fallback() {
    let ev = parse_event(r#"{"choices":[{"delta":{"content":"unterminated"}}"#);
    assert!(ev.fallback_needed);
}

#[test]
fn multi_choice_still_safe() {
    let ev = parse_event(
        r#"{"choices":[{"index":0,"delta":{"content":"first"}},{"index":1,"delta":{"content":"second"}}]}"#,
    );
    assert!(!ev.fallback_needed);
    assert_eq!(ev.content.as_deref(), Some("first"));
}

// ---- [W3 Phase B] compact-JSON bridge serializer ----

#[test]
fn compact_json_escapes_and_keeps_args_verbatim() {
    let ev = SseEvent {
        kind: Kind::ChatDelta,
        content: Some("hi \"q\"\n".to_string()),
        reasoning: None,
        role: Some("assistant".to_string()),
        finish_reason: None,
        tool_calls: vec![ToolCallDelta {
            index: Some(0),
            id: None,
            name: Some("file_read".to_string()),
            args_chunk: Some(r#"{"path":"/a"}"#.to_string()),
        }],
        has_usage: false,
        fallback_needed: false,
    };
    let j = ev.to_compact_json();
    assert!(j.starts_with("{\"fallback_needed\":false,\"kind\":\"chat_delta\""));
    // decoded content is RE-escaped for the tiny JSON
    assert!(j.contains("\"content\":\"hi \\\"q\\\"\\n\""));
    assert!(j.contains("\"role\":\"assistant\""));
    // args_chunk round-trips: escaped as a string value, org.json getString
    // on the Kotlin side returns the raw accumulator chunk verbatim
    assert!(j.contains(
        "\"tool_calls\":[{\"index\":0,\"id\":null,\"name\":\"file_read\",\"arguments\":\"{\\\"path\\\":\\\"/a\\\"}\"}]"
    ));
    // fallback flag stays honest through serialization
    let mut f = SseEvent::default();
    f.fallback_needed = true;
    assert!(f.to_compact_json().starts_with("{\"fallback_needed\":true"));
}
