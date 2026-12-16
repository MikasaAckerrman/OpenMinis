//! [W3-A1] Golden pins for the SSE scanner: the shapes OpenAIProvider's
//! chat-completions loop actually consumes, the mirror contract (absent /
//! null / value), the fallback triggers, and the bridge record.
//!
//! NOTE on fixtures: raw strings (r#"..."#) keep backslashes VERBATIM, so
//! `\n` inside a fixture is the two-char JSON escape, and `\"` the JSON
//! escaped-quote — exactly what the wire carries.

use super::sse::record;
use super::sse::*;

const TEXT_DELTA: &str = r#"{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"m","system_fingerprint":"fp","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi"},"logprobs":null,"finish_reason":null}]}"#;
const TOOL_CALL_FIRST: &str = r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"file_read","arguments":""}}]},"finish_reason":null}]}"#;

fn parsed(payload: &str) -> SseEvent {
    parse_event(payload)
}

fn value<T: Clone + std::fmt::Debug>(field: &Field<T>) -> T {
    match field {
        Field::Value(v) => v.clone(),
        other => panic!("not a value: {other:?}"),
    }
}

/// choices[0] of a mirrorable event.
fn choice_of(payload: &str) -> Choice {
    let ev = parsed(payload);
    assert!(!ev.fallback_needed, "fixture must be mirrorable: {payload}");
    value(&ev.choices)[0].clone()
}

fn delta_of(payload: &str) -> Delta {
    value(&choice_of(payload).delta)
}

// ---- chat-completions: the consumed surface ----

#[test]
fn chat_text_delta_mirrors_presence() {
    let ev = parsed(TEXT_DELTA);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.kind, Kind::ChatDelta);
    let c = choice_of(TEXT_DELTA);
    assert_eq!(value(&c.delta).content, Field::Value("Hi".into()));
    // `"finish_reason": null` on the wire is PRESENCE, not absence
    assert_eq!(c.finish_reason, Field::Null);
    assert_eq!(ev.usage, Field::Absent);
}

#[test]
fn deepseek_nulls_and_empty_reasoning_are_mirrored() {
    let p =
        r#"{"choices":[{"delta":{"content":null,"reasoning_content":""},"finish_reason":null}]}"#;
    let d = delta_of(p);
    assert_eq!(d.content, Field::Null);
    // an empty string counts: the loop round-trips `reasoning_content: ""`
    assert_eq!(d.reasoning_content, Field::Value(String::new()));
    assert_eq!(d.reasoning, Field::Absent);
    assert_eq!(choice_of(p).finish_reason, Field::Null);
}

#[test]
fn reasoning_keys_stay_separate_both_present() {
    // The loop reads reasoning_content with priority (rc.ifEmpty { reasoning })
    // and tracks key presence of each — a merged field would diverge.
    let d = delta_of(
        r#"{"choices":[{"delta":{"reasoning":"generic","reasoning_content":"deepseek"}}]}"#,
    );
    assert_eq!(d.reasoning_content, Field::Value("deepseek".into()));
    assert_eq!(d.reasoning, Field::Value("generic".into()));
}

#[test]
fn tool_call_first_chunk() {
    let calls = value(&delta_of(TOOL_CALL_FIRST).tool_calls);
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].index, Field::Value(0));
    assert_eq!(calls[0].id, Field::Value("call_1".into()));
    let f = value(&calls[0].function);
    assert_eq!(f.name, Field::Value("file_read".into()));
    assert_eq!(f.arguments, Field::Value(String::new()));
}

#[test]
fn tool_call_arguments_are_decoded_like_org_json_would() {
    // [W3-D1] The loop appends what org.json's optString RETURNS — the chunk
    // with its escapes resolved. Carrying it raw ({\"pa) would stitch a
    // broken arguments JSON out of perfectly valid wire chunks.
    let p = r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"type":"function","function":{"arguments":"{\"pa"}}]},"finish_reason":null}]}"#;
    let calls = value(&delta_of(p).tool_calls);
    assert_eq!(calls[0].index, Field::Value(0));
    // continuation chunks repeat the id as null — that is not a fallback
    assert_eq!(calls[0].id, Field::Null);
    let f = value(&calls[0].function);
    assert_eq!(f.name, Field::Absent);
    assert_eq!(f.arguments, Field::Value(r#"{"pa"#.into()));
}

#[test]
fn tool_call_top_level_name_is_not_read() {
    // the loop looks up function.name only — a flat `name` is none of its business
    let p = r#"{"choices":[{"delta":{"tool_calls":[{"id":"c","name":"flat","function":{"arguments":"{}"}}]}}]}"#;
    let calls = value(&delta_of(p).tool_calls);
    assert_eq!(calls[0].index, Field::Absent);
    assert_eq!(value(&calls[0].function).name, Field::Absent);
}

#[test]
fn finish_reason_and_usage_verbatim() {
    let p = r#"{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10, "completion_tokens":5, "prompt_tokens_details":{"cached_tokens":3}}}"#;
    let ev = parsed(p);
    assert_eq!(
        choice_of(p).finish_reason,
        Field::Value("tool_calls".into())
    );
    // byte-for-byte wire text, inner whitespace included — org.json owns the schema
    assert_eq!(
        ev.usage,
        Field::Value(
            r#"{"prompt_tokens":10, "completion_tokens":5, "prompt_tokens_details":{"cached_tokens":3}}"#.into()
        )
    );
}

#[test]
fn usage_only_event_is_mirrored() {
    let ev = parsed(r#"{"choices":[],"created":1,"usage":{"total_tokens":1}}"#);
    assert!(!ev.fallback_needed);
    assert_eq!(ev.choices, Field::Value(vec![]));
    assert!(ev.record_for_bridge().is_some());
}

#[test]
fn null_choices_delta_and_usage_mirror_as_null() {
    let ev = parsed(r#"{"choices":null,"usage":null}"#);
    assert_eq!(ev.choices, Field::Null);
    assert_eq!(ev.usage, Field::Null);
    assert!(!ev.has_consumed_data());

    let c = choice_of(r#"{"choices":[{"delta":null,"finish_reason":"length"}]}"#);
    assert_eq!(c.delta, Field::Null);
    assert_eq!(c.finish_reason, Field::Value("length".into()));
}

#[test]
fn index_integer_literals_are_mirrored() {
    let with_index = |literal: &str| {
        let p = r#"{"choices":[{"delta":{"tool_calls":[{"index":INDEX,"id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#
            .replace("INDEX", literal);
        value(&delta_of(&p).tool_calls)[0].index.clone()
    };
    assert_eq!(with_index("7"), Field::Value(7));
    assert_eq!(with_index("-1"), Field::Value(-1));
    assert_eq!(with_index("2147483647"), Field::Value(i32::MAX));
    assert_eq!(with_index("-2147483648"), Field::Value(i32::MIN));
    assert_eq!(with_index("null"), Field::Null);
    // absent and null are different states that both mean optInt default 0
    let p = r#"{"choices":[{"delta":{"tool_calls":[{"id":"c"}]}}]}"#;
    assert_eq!(value(&delta_of(p).tool_calls)[0].index, Field::Absent);
}

// ---- delegation: everything the scanner will not vouch for ----

#[test]
fn inline_error_goes_to_org_json() {
    // OpenRouter inlines errors with no choices; the loop maps the object
    // through mapHttpError(code, event.toString()) — it needs the WHOLE event.
    for p in [
        r#"{"error":{"code":429,"message":"rate limited"}}"#,
        r#"{"error":"boom","choices":[{"delta":{"content":"a"}}]}"#,
    ] {
        let ev = parsed(p);
        assert!(ev.fallback_needed, "{p}");
        assert!(ev.record_for_bridge().is_none(), "{p}");
    }
    // a literal null is what optJSONObject treats as absent
    assert!(!parsed(r#"{"error":null,"choices":[{"delta":{"content":"a"}}]}"#).fallback_needed);
}

#[test]
fn nothing_consumed_stays_on_the_org_json_path() {
    for p in [
        r#"{"choices":[{"delta":{},"finish_reason":null}]}"#,
        r#"{"id":"x","object":"chat.completion.chunk"}"#,
        r#"{"ping":1}"#,
        "{}",
        r#"{"choices":[],"usage":null}"#,
        // null where the loop never tests presence reads as empty strings
        r#"{"choices":[{"delta":{"content":null,"tool_calls":null},"finish_reason":null}]}"#,
    ] {
        let ev = parsed(p);
        assert!(!ev.fallback_needed, "well-formed, just empty: {p}");
        assert!(!ev.has_consumed_data(), "{p}");
        assert!(ev.record_for_bridge().is_none(), "{p}");
    }
}

#[test]
fn reasoning_key_presence_alone_is_consumed_data() {
    // `d.has("reasoning_content")` flips sawReasoningField even on a null or
    // empty value — such an event must reach the loop through the record.
    for p in [
        r#"{"choices":[{"delta":{"reasoning_content":null},"finish_reason":null}]}"#,
        r#"{"choices":[{"delta":{"reasoning":""},"finish_reason":null}]}"#,
        r#"{"choices":[{"delta":{"content":null,"reasoning_content":""},"finish_reason":null}]}"#,
    ] {
        let ev = parsed(p);
        assert!(!ev.fallback_needed, "{p}");
        assert!(ev.has_consumed_data(), "{p}");
        assert!(ev.record_for_bridge().is_some(), "{p}");
    }
}

#[test]
fn responses_api_events_are_out_of_scope() {
    let ev = parsed(r#"{"type":"response.output_text.delta","delta":"text chunk"}"#);
    assert_eq!(ev.kind, Kind::ResponsesTyped);
    assert!(ev.record_for_bridge().is_none());
}

#[test]
fn done_marker() {
    let ev = parse_event("[DONE]");
    assert_eq!(ev.kind, Kind::DoneMarker);
    assert!(!ev.fallback_needed);
    assert!(ev.record_for_bridge().is_none());
}

#[test]
fn consumed_keys_of_unexpected_type_go_to_org_json() {
    // org.json coerces these (optString stringifies an array, optInt parses
    // a numeric string); the loop must see org.json's coercion, not a guess.
    for p in [
        r#"{"choices":[{"delta":{"content":["part"]}}]}"#,
        r#"{"choices":[{"delta":{"reasoning_content":5}}]}"#,
        r#"{"choices":[{"delta":{"reasoning":true}}]}"#,
        r#"{"choices":[{"delta":[]}]}"#,
        r#"{"choices":[{"delta":"x"}]}"#,
        r#"{"choices":[{"finish_reason":0}]}"#,
        r#"{"choices":[{"finish_reason":"ok"}],"usage":[1]}"#,
        r#"{"choices":[{"finish_reason":"ok"}],"usage":"x"}"#,
        r#"{"choices":[{"delta":{"tool_calls":{}}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[null]}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[{"function":"f"}]}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[{"function":{"name":[]}}]}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[{"index":"0","id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[{"index":1.0,"id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#,
        r#"{"choices":[{"delta":{"tool_calls":[{"index":2147483648,"id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#,
        r#"{"choices":{"0":1}}"#,
        r#"{"choices":"x"}"#,
        r#"[{"delta":{"content":"a"}}]"#,
        // …and a non-object array member: the loop throws on those
        r#"{"choices":[null]}"#,
        r#"{"choices":[5, 6]}"#,
    ] {
        assert!(parsed(p).fallback_needed, "{p}");
    }
}

// ---- strictness: a lenient accept would resurrect an event org.json drops ----

#[test]
fn malformed_triggers_fallback() {
    for p in [
        r#"{"choices":[{"delta":{"content":"unterminated"}}"#,
        r#"{"choices":[{"delta":{"content":"a"},"x":foo}]}"#, // unquoted literal
        r#"{"choices":[{"delta":{"content":"a"},}]}"#,        // trailing comma
        r#"{"choices":[{"delta":{"content":"a"}}]} x"#,       // trailing junk
        r#"{"choices":[/*c*/{"delta":{"content":"a"}}]}"#,    // comment
        r#"{"x":1e999,"choices":[{"delta":{"content":"a"}}]}"#, // not a finite double
        r#"{'choices':[{'delta':{'content':'a'}}]}"#,         // single quotes
        r#"{"x":"\q","choices":[{"delta":{"content":"a"}}]}"#, // bad escape
        r#"{"x":"\u12G4","choices":[{"delta":{"content":"a"}}]}"#, // bad \u hex
        r#"{"x":01,"choices":[{"delta":{"content":"a"}}]}"#,  // leading zero
        r#"{"x":+1,"choices":[{"delta":{"content":"a"}}]}"#,  // plus sign
        r#"{"x":.5,"choices":[{"delta":{"content":"a"}}]}"#,  // bare fraction
        r#"{"x":1.,"choices":[{"delta":{"content":"a"}}]}"#,  // bare dot
        r#"{"x":1e,"choices":[{"delta":{"content":"a"}}]}"#,  // bare exponent
        r#"{"x":tru,"choices":[{"delta":{"content":"a"}}]}"#, // broken literal
        r#"{"x":nullx,"choices":[{"delta":{"content":"a"}}]}"#, // literal tail
        r#"{"choices":[{"delta":{"conte\u006et":"a"}}]}"#,    // escaped key = content
        r#"{"choices":[{"delta":{"content":"a"} "x":1}]}"#,   // missing comma
        r#"{"choices":[{"delta":{"content":"a"} "x" 1}]}"#,   // missing colon
    ] {
        assert!(parsed(p).fallback_needed, "{p}");
    }
    // a raw control char inside a string is not JSON either
    let raw_tab = "{\"choices\":[{\"delta\":{\"content\":\"a\traw\"}}]}";
    assert!(parsed(raw_tab).fallback_needed, "raw tab in string");
}

#[test]
fn skipped_nesting_is_bounded() {
    let nest = |n: usize| {
        format!(
            "{{\"x\":{}0{},\"choices\":[{{\"delta\":{{\"content\":\"a\"}}}}]}}",
            "[".repeat(n),
            "]".repeat(n)
        )
    };
    assert!(
        !parsed(&nest(60)).fallback_needed,
        "deep-but-sane payload mirrors"
    );
    assert!(
        parsed(&nest(100)).fallback_needed,
        "pathological nesting delegates"
    );
}

#[test]
fn unpaired_surrogates_go_to_org_json() {
    for p in [
        r#"{"choices":[{"delta":{"content":"\ud800"}}]}"#, // lone high
        r#"{"choices":[{"delta":{"content":"\udc00"}}]}"#, // lone low
        r#"{"choices":[{"delta":{"content":"\ud83d\ud83d"}}]}"#, // high + high
        r#"{"choices":[{"delta":{"content":"\ud83dx"}}]}"#, // high, no mate
    ] {
        assert!(parsed(p).fallback_needed, "{p}");
    }
}

// ---- decoding ----

#[test]
fn escapes_decode_and_surrogate_pairs() {
    // a<LF>b<QUOTE>q<BACKSLASH>slash — raw emoji and the \u escaped form agree
    let d = delta_of(
        r#"{"choices":[{"delta":{"content":"a\nb\"q\\slash 😀 \u00e9 \/ \uD83D\uDE00"}}]}"#,
    );
    assert_eq!(d.content, Field::Value("a\nb\"q\\slash 😀 é / 😀".into()));
}

#[test]
fn multi_choice_mirrors_only_the_first() {
    let p = r#"{"choices":[{"index":0,"delta":{"content":"first"}},{"index":1,"delta":{"content":"second"}}]}"#;
    let choices = value(&parsed(p).choices);
    assert_eq!(choices.len(), 1);
    assert_eq!(
        value(&choices[0].delta).content,
        Field::Value("first".into())
    );
    // the dropped tail is still validated like the rest of the payload
    assert!(parsed(r#"{"choices":[{"delta":{"content":"first"}},{"delta":]}]}"#).fallback_needed);
}

#[test]
fn whitespace_between_tokens_is_tolerated() {
    // whitespace is legal between every pair of tokens: around separators,
    // before keys, before values — inside skipped values as much as consumed ones
    let spaced = "{ \"choices\" : [ { \"delta\" : { \"content\" : \"a\" , \"tool_calls\" : [ { \"index\" : 0 , \"id\" : \"c\" } ] } , \"finish_reason\" : \"stop\" } ] , \"usage\" : { \"a\" : 1 , \"b\" : [ 1 , 2 ] } }\n";
    let tight = r#"{"choices":[{"delta":{"content":"a","tool_calls":[{"index":0,"id":"c"}]},"finish_reason":"stop"}],"usage":{"a":1,"b":[1,2]}}"#;
    let a = parsed(spaced);
    let b = parsed(tight);
    assert!(!a.fallback_needed, "spaced payload mirrors");
    assert_eq!(a.choices, b.choices);
    assert_eq!(
        a.usage,
        Field::Value(r#"{ "a" : 1 , "b" : [ 1 , 2 ] }"#.into()),
        "usage keeps its own spacing — org.json parses the same text either way"
    );
}

#[test]
fn duplicate_keys_go_to_org_json() {
    // What org.json makes of a duplicate depends on its build: the
    // Harmony-derived one keeps the last value, the upstream one throws and
    // the legacy path drops the event. Either way it is org.json's call —
    // in consumed objects and skipped ones alike, at any depth.
    for p in [
        r#"{"choices":[{"delta":{"content":"a","content":"b"}}]}"#,
        r#"{"choices":[{"delta":{"content":"a","reasoning":"r","reasoning":null}}]}"#,
        r#"{"choices":[{"delta":{"content":"a"}}],"choices":null}"#,
        r#"{"id":"a","id":"b","choices":[{"delta":{"content":"a"}}]}"#,
        r#"{"choices":[{"delta":{"content":"a"},"x":{"k":1,"k":2}}]}"#,
        r#"{"choices":[{"delta":{"content":"a","x":[[{"z":1,"z":2}]]}}]}"#,
        r#"{"choices":[{"delta":{"content":"a"}}],"usage":{"a":1,"a":2}}"#,
        r#"{"choices":[{"delta":{"content":"a"}}],"error":null,"error":null}"#,
    ] {
        assert!(parsed(p).fallback_needed, "{p}");
    }
    // The same key in two objects that are not nested in each other is
    // ordinary JSON, and so is an empty key.
    let ev = parsed(
        r#"{"choices":[{"delta":{"content":"a","x":{"content":"b"}},"y":{"content":"c"}}],"":{"content":"d"}}"#,
    );
    assert!(!ev.fallback_needed, "{ev:?}");
    assert_eq!(
        delta_of(r#"{"choices":[{"delta":{"content":"a","x":{"content":"b"}}}]}"#).content,
        Field::Value("a".into())
    );
}

#[test]
fn key_path_width_is_bounded() {
    // top level: n filler keys + choices; then delta, then content
    let with = |n: usize| {
        let fillers: String = (0..n).map(|k| format!(r#""k{k}":0,"#)).collect();
        format!(r#"{{{fillers}"choices":[{{"delta":{{"content":"a"}}}}]}}"#)
    };
    assert!(
        !parsed(&with(61)).fallback_needed,
        "61 + choices + delta + content = 64 keys mirror"
    );
    assert!(
        parsed(&with(62)).fallback_needed,
        "62 + choices + delta + content = 65 keys delegate"
    );
}

// ---- [W3 Phase B → D1] bridge record ----

/// Test-side decoder: a record back to JSON text — an independent read of
/// the layout (the production decoder is SseNative.kt).
fn record_to_json(rec: &[u8]) -> String {
    const KEYS: [&str; 14] = [
        "",
        "choices",
        "delta",
        "content",
        "reasoning_content",
        "reasoning",
        "tool_calls",
        "finish_reason",
        "usage",
        "index",
        "id",
        "function",
        "name",
        "arguments",
    ];
    struct Cur<'a> {
        b: &'a [u8],
        p: usize,
    }
    fn i32le(c: &mut Cur) -> i32 {
        let v = i32::from_le_bytes(c.b[c.p..c.p + 4].try_into().unwrap());
        c.p += 4;
        v
    }
    fn text(c: &mut Cur) -> String {
        let n = i32le(c) as usize;
        let s = std::str::from_utf8(&c.b[c.p..c.p + n]).unwrap().to_string();
        c.p += n;
        s
    }
    fn quote(s: &str, out: &mut String) {
        out.push('"');
        for ch in s.chars() {
            match ch {
                '"' => out.push_str("\\\""),
                '\\' => out.push_str("\\\\"),
                '\n' => out.push_str("\\n"),
                '\t' => out.push_str("\\t"),
                '\r' => out.push_str("\\r"),
                c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
                c => out.push(c),
            }
        }
        out.push('"');
    }
    fn value(c: &mut Cur, out: &mut String) {
        match c.b[c.p] {
            record::NULL => {
                c.p += 1;
                out.push_str("null");
            }
            record::STRING => {
                c.p += 1;
                quote(&text(c), out);
            }
            record::INT => {
                c.p += 1;
                out.push_str(&i32le(c).to_string());
            }
            record::RAW => {
                c.p += 1;
                out.push_str(&text(c));
            }
            tag @ (record::OBJECT | record::ARRAY) => {
                c.p += 1;
                let (open, close) = if tag == record::OBJECT {
                    ('{', '}')
                } else {
                    ('[', ']')
                };
                out.push(open);
                for i in 0..i32le(c) {
                    if i > 0 {
                        out.push(',');
                    }
                    if tag == record::OBJECT {
                        quote(KEYS[c.b[c.p] as usize], out);
                        c.p += 1;
                        out.push(':');
                    }
                    value(c, out);
                }
                out.push(close);
            }
            other => panic!("unknown record tag {other} at {}", c.p),
        }
    }

    assert_eq!(rec[0], record::FORMAT);
    let mut c = Cur { b: rec, p: 1 };
    let mut out = String::new();
    value(&mut c, &mut out);
    assert_eq!(c.p, rec.len(), "record must be consumed exactly");
    out
}

/// The record of `payload` as JSON text; payloads that delegate get "∅".
fn mirrored(payload: &str) -> String {
    parsed(payload)
        .record_for_bridge()
        .map(|r| record_to_json(&r))
        .unwrap_or_else(|| "∅".to_string())
}

#[test]
fn record_mirrors_absent_null_value() {
    // only consumed keys, presence and null kept; dropped: id/object/created/
    // model/fingerprint/index/logprobs/role/type
    assert_eq!(
        mirrored(TEXT_DELTA),
        r#"{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}"#
    );
    assert_eq!(
        mirrored(
            r#"{"choices":[{"delta":{"content":null,"reasoning_content":""},"finish_reason":null}]}"#
        ),
        r#"{"choices":[{"delta":{"content":null,"reasoning_content":""},"finish_reason":null}]}"#
    );
    assert_eq!(
        mirrored(TOOL_CALL_FIRST),
        r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"file_read","arguments":""}}]},"finish_reason":null}]}"#
    );
    assert_eq!(
        mirrored(
            r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"function":{"arguments":"{\"pa"}}]},"finish_reason":null}]}"#
        ),
        r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"function":{"arguments":"{\"pa"}}]},"finish_reason":null}]}"#
    );
    assert_eq!(
        mirrored(
            r#"{"choices":[{"delta":{"tool_calls":[{"id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#
        ),
        r#"{"choices":[{"delta":{"tool_calls":[{"id":"c","function":{"name":"n","arguments":"{}"}}]}}]}"#
    );
    // usage rides as its verbatim wire text — inner spacing included
    assert_eq!(
        mirrored(
            r#"{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"a": 1, "b": [true, null]}}"#
        ),
        r#"{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"a": 1, "b": [true, null]}}"#
    );
    assert_eq!(
        mirrored(r#"{"choices":[],"usage":{"total_tokens":1}}"#),
        r#"{"choices":[],"usage":{"total_tokens":1}}"#
    );
    assert_eq!(
        mirrored(r#"{"choices":[{"delta":null,"finish_reason":"length"}]}"#),
        r#"{"choices":[{"delta":null,"finish_reason":"length"}]}"#
    );
    // wire key order is free; the record order is fixed
    assert_eq!(
        mirrored(
            r#"{"usage":{"b":2},"choices":[{"finish_reason":"stop","delta":{"content":"a"}}]}"#
        ),
        r#"{"choices":[{"delta":{"content":"a"},"finish_reason":"stop"}],"usage":{"b":2}}"#
    );
    assert_eq!(mirrored(r#"{"error":{"code":1}}"#), "∅");
    assert_eq!(mirrored(r#"{"choices":[{"delta":{}}]}"#), "∅");
}

#[test]
fn record_layout_pins() {
    // {"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}
    let rec = parsed(TEXT_DELTA).record_for_bridge().unwrap();
    assert_eq!(rec[0], record::FORMAT);
    assert_eq!(rec[1], record::OBJECT);
    assert_eq!(&rec[2..6], &1i32.to_le_bytes()); // root: choices
    assert_eq!(rec[6], record::CHOICES);
    assert_eq!(rec[7], record::ARRAY);
    assert_eq!(&rec[8..12], &1i32.to_le_bytes()); // one choice
    assert_eq!(rec[12], record::OBJECT);
    assert_eq!(&rec[13..17], &2i32.to_le_bytes()); // delta + finish_reason
    assert_eq!(rec[17], record::DELTA);
    assert_eq!(rec[18], record::OBJECT);
    assert_eq!(&rec[19..23], &1i32.to_le_bytes()); // content
    assert_eq!(rec[23], record::CONTENT);
    assert_eq!(rec[24], record::STRING);
    assert_eq!(&rec[25..29], &2i32.to_le_bytes()); // "Hi"
    assert_eq!(&rec[29..31], b"Hi");
    assert_eq!(rec[31], record::FINISH_REASON);
    assert_eq!(rec[32], record::NULL);
    assert_eq!(rec.len(), 33);
}
