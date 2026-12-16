//! [P5-context-native] Unit tests for the Rust context kernel (JSON protocol
//! in, canonical JSON out). The cross-language vectors are pinned separately
//! in `context_vectors.rs`.

use super::context::json::{self, Json};
use super::context::*;

fn q(s: &str) -> String {
    let mut v = Vec::new();
    json::write_string(&mut v, s);
    String::from_utf8(v).unwrap()
}

fn call(op: i32, input: &str) -> String {
    let out = run(op, input.as_bytes()).unwrap_or_else(|e| panic!("op {op} input {input}: {e:?}"));
    String::from_utf8(out).expect("utf8 response")
}

fn parsed(op: i32, input: &str) -> Json {
    let text = call(op, input);
    json::parse(&text).expect("response is JSON")
}

fn int(out: &Json, key: &str) -> i64 {
    out.get(key)
        .and_then(|v| v.as_i64())
        .unwrap_or_else(|| panic!("missing int {key} in {out:?}"))
}

fn text(out: &Json, key: &str) -> String {
    out.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or_else(|| panic!("missing string {key} in {out:?}"))
        .to_string()
}

fn boolean(out: &Json, key: &str) -> bool {
    out.get(key)
        .and_then(|v| v.as_bool())
        .unwrap_or_else(|| panic!("missing bool {key} in {out:?}"))
}

// ---- estimator ----

#[test]
fn estimator_values_match_the_kotlin_ratio() {
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":0}"#), r#"{"tokens":0}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":-5}"#), r#"{"tokens":0}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":1}"#), r#"{"tokens":1}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":3}"#), r#"{"tokens":1}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":4}"#), r#"{"tokens":2}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":7}"#), r#"{"tokens":2}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":8}"#), r#"{"tokens":3}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":100}"#), r#"{"tokens":29}"#);
    assert_eq!(call(OP_ESTIMATE, r#"{"chars":3500}"#), r#"{"tokens":1000}"#);
    // Double.toInt() saturation in Kotlin.
    assert_eq!(estimate_of_chars(i64::MAX), i32::MAX);
    assert_eq!(
        call(OP_ESTIMATE, r#"{"chars":9223372036854775807}"#),
        r#"{"tokens":2147483647}"#
    );
}

// ---- budget ----

#[test]
fn budget_reproduces_the_zcode_table() {
    let b = parsed(OP_BUDGET, r#"{"window":64000,"maxOutputTokens":0}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (21_000, 30_000));
    let b = parsed(OP_BUDGET, r#"{"window":128000,"maxOutputTokens":0}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (21_000, 94_000));
    let b = parsed(OP_BUDGET, r#"{"window":200000,"maxOutputTokens":0}"#);
    assert_eq!(
        (int(&b, "reserve"), int(&b, "threshold")),
        (21_000, 166_000)
    );
    let b = parsed(OP_BUDGET, r#"{"window":400000,"maxOutputTokens":0}"#);
    assert_eq!(
        (int(&b, "reserve"), int(&b, "threshold")),
        (32_000, 355_000)
    );
    let b = parsed(OP_BUDGET, r#"{"window":1000000,"maxOutputTokens":0}"#);
    assert_eq!(
        (int(&b, "reserve"), int(&b, "threshold")),
        (32_000, 955_000)
    );
}

#[test]
fn budget_declared_ceiling_and_small_windows() {
    let b = parsed(OP_BUDGET, r#"{"window":200000,"maxOutputTokens":8000}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (8_000, 179_000));
    let b = parsed(OP_BUDGET, r#"{"window":1000000,"maxOutputTokens":128000}"#);
    assert_eq!(
        (int(&b, "reserve"), int(&b, "threshold")),
        (80_000, 907_000)
    );
    let b = parsed(OP_BUDGET, r#"{"window":1000000,"maxOutputTokens":64000}"#);
    assert_eq!(
        (int(&b, "reserve"), int(&b, "threshold")),
        (64_000, 923_000)
    );
    // W − 21K − 13K < 0 clamps to 0.
    let b = parsed(OP_BUDGET, r#"{"window":32000,"maxOutputTokens":0}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (21_000, 0));
    let b = parsed(OP_BUDGET, r#"{"window":0,"maxOutputTokens":0}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (0, 0));
    let b = parsed(OP_BUDGET, r#"{"window":-1,"maxOutputTokens":0}"#);
    assert_eq!((int(&b, "reserve"), int(&b, "threshold")), (0, 0));
}

// ---- policy ----

#[test]
fn policy_200k_separates_warning_t_from_auto_line() {
    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":200000,"maxOutputTokens":0,"estimatedTokens":166000}"#,
    );
    assert_eq!(int(&p, "offloadThreshold"), 160_000);
    assert_eq!(int(&p, "offloadTarget"), 140_000);
    assert_eq!(int(&p, "compactThreshold"), 166_000);
    assert_eq!(int(&p, "autoCompactThreshold"), 180_000);
    assert!(!boolean(&p, "exhaustedOnly"));
    assert!(boolean(&p, "manualCompactAllowed"));
    // 166K is past T but before the auto line (180K).
    assert_eq!(text(&p, "check"), "OK");
    assert_eq!(text(&p, "checkWarning"), "NEEDS_COMPACT");
    assert!(boolean(&p, "shouldOffload"));

    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":200000,"maxOutputTokens":0,"estimatedTokens":180000}"#,
    );
    assert_eq!(text(&p, "check"), "NEEDS_COMPACT");
    assert_eq!(text(&p, "checkWarning"), "NEEDS_COMPACT");
}

#[test]
fn policy_tiers_and_declared_ceiling() {
    // 64K tier: T=30K warning, old 54K action line.
    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":64000,"maxOutputTokens":0,"estimatedTokens":30000}"#,
    );
    assert_eq!(int(&p, "offloadThreshold"), 44_000);
    assert_eq!(int(&p, "offloadTarget"), 34_000);
    assert_eq!(int(&p, "compactThreshold"), 30_000);
    assert_eq!(int(&p, "autoCompactThreshold"), 54_000);
    assert_eq!(text(&p, "check"), "OK");
    assert_eq!(text(&p, "checkWarning"), "NEEDS_COMPACT");
    assert!(!boolean(&p, "shouldOffload"));

    // 32-64K tier: offload-only, exhaust line = offload threshold.
    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":50000,"maxOutputTokens":0,"estimatedTokens":40000}"#,
    );
    assert_eq!(int(&p, "offloadThreshold"), 40_000);
    assert_eq!(int(&p, "offloadTarget"), 35_000);
    assert_eq!(int(&p, "compactThreshold"), 0);
    assert_eq!(int(&p, "autoCompactThreshold"), 0);
    assert!(boolean(&p, "exhaustedOnly"));
    assert!(boolean(&p, "manualCompactAllowed"));
    assert_eq!(text(&p, "check"), "EXHAUSTED");
    assert_eq!(text(&p, "checkWarning"), "EXHAUSTED");
    assert!(boolean(&p, "shouldOffload"));

    // <32K tier: no compact/offload; exhaust = 90% of window.
    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":20000,"maxOutputTokens":0,"estimatedTokens":18000}"#,
    );
    assert_eq!(int(&p, "offloadThreshold"), 0);
    assert_eq!(int(&p, "compactThreshold"), 0);
    assert!(boolean(&p, "exhaustedOnly"));
    assert!(!boolean(&p, "manualCompactAllowed"));
    assert_eq!(text(&p, "check"), "EXHAUSTED");
    assert!(!boolean(&p, "shouldOffload"));

    // 1M window + Claude 128K ceiling: T 907K, auto 980K.
    let p = parsed(
        OP_POLICY,
        r#"{"contextWindow":1000000,"maxOutputTokens":128000,"estimatedTokens":907000}"#,
    );
    assert_eq!(int(&p, "compactThreshold"), 907_000);
    assert_eq!(int(&p, "autoCompactThreshold"), 980_000);
    assert_eq!(text(&p, "check"), "OK");
    assert_eq!(text(&p, "checkWarning"), "NEEDS_COMPACT");
}

// ---- live diet ----

fn user_msg() -> String {
    r#"{"role":"USER"}"#.to_string()
}

fn assistant_msg(has_tool_calls: bool) -> String {
    if has_tool_calls {
        r#"{"role":"ASSISTANT","hasToolCalls":true}"#.to_string()
    } else {
        r#"{"role":"ASSISTANT"}"#.to_string()
    }
}

fn tool_msg(len: i32, path: Option<&str>, failed: bool, is_stub: bool) -> String {
    format!(
        "{{\"role\":\"TOOL\",\"textLen\":{len},\"isStub\":{is_stub},\"toolFailed\":{failed},\"path\":{}}}",
        path.map(q).unwrap_or_else(|| "null".to_string())
    )
}

fn live_input(keep: i32, min_chars: i32, messages: &[String]) -> String {
    format!(
        "{{\"keepRecentGroups\":{keep},\"minCharsToClear\":{min_chars},\"messages\":[{}]}}",
        messages.join(",")
    )
}

fn seven_groups(result_chars: i32) -> Vec<String> {
    let mut msgs = vec![user_msg()];
    for i in 1..=7 {
        msgs.push(assistant_msg(true));
        msgs.push(tool_msg(
            result_chars,
            Some(&format!("/tmp/f{i}.txt")),
            false,
            false,
        ));
    }
    msgs
}

#[test]
fn live_diet_keeps_five_newest_groups_and_clears_old_with_path() {
    let input = live_input(5, 10, &seven_groups(100));
    let out = parsed(OP_LIVE_DIET, &input);

    assert_eq!(int(&out, "groupsTotal"), 7);
    assert_eq!(int(&out, "groupsKept"), 5);
    assert_eq!(int(&out, "cleared"), 2);
    assert_eq!(int(&out, "keptOld"), 0);
    assert_eq!(int(&out, "resultCharsBefore"), 700);

    let edits = out.get("edits").and_then(|v| v.as_array()).unwrap();
    assert_eq!(edits.len(), 2);
    assert_eq!(int(&edits[0], "index"), 2);
    assert_eq!(int(&edits[1], "index"), 4);
    let stub = "[old tool result content cleared — 100 chars; re-read /tmp/f1.txt]";
    assert_eq!(text(&edits[0], "text"), stub);
    assert_eq!(
        text(&edits[1], "text"),
        "[old tool result content cleared — 100 chars; re-read /tmp/f2.txt]"
    );
    let stub_len = stub.encode_utf16().count() as i64;
    assert_eq!(int(&out, "resultCharsAfter"), 500 + 2 * stub_len);
    assert_eq!(int(&out, "charsSaved"), 200 - 2 * stub_len);
}

#[test]
fn live_diet_never_clears_failed_or_small_or_already_stub() {
    // 8 groups, keep 5 -> groups 1..3 are old.
    let mut msgs = vec![user_msg()];
    for i in 1..=8 {
        msgs.push(assistant_msg(true));
        let (len, failed, is_stub) = match i {
            1 => (100, true, false), // failed: never cleared
            2 => (5, false, false),  // 5 <= min 10: kept
            3 => (
                // already a stub (prefix + rest), length in UTF-16 units
                (format!("{LIVE_MARKER_PREFIX} already a stub]")
                    .encode_utf16()
                    .count()) as i32,
                false,
                true,
            ),
            _ => (100, false, false),
        };
        msgs.push(tool_msg(len, Some(&format!("/f{i}")), failed, is_stub));
    }
    let input = live_input(5, 10, &msgs);
    let out = parsed(OP_LIVE_DIET, &input);
    assert_eq!(int(&out, "groupsTotal"), 8);
    assert_eq!(int(&out, "groupsKept"), 5);
    assert_eq!(int(&out, "cleared"), 0);
    assert_eq!(int(&out, "keptOld"), 3);
    assert_eq!(
        int(&out, "resultCharsBefore"),
        int(&out, "resultCharsAfter")
    );
    assert!(out.get("edits").unwrap().as_array().unwrap().is_empty());
}

#[test]
fn live_diet_path_metadata_and_utf16_lengths() {
    // UTF-16 length comes as metadata (6 units for "é😀abc"), 6 groups keep 5:
    // group 1 (c1) is the only old one.
    let msgs = vec![
        user_msg(),
        assistant_msg(true),
        tool_msg(6, Some("/z/p.txt"), false, false),
        assistant_msg(true),
        tool_msg(7, None, false, false),
        assistant_msg(true),
        tool_msg(7, None, false, false),
        assistant_msg(true),
        tool_msg(7, None, false, false),
        assistant_msg(true),
        tool_msg(7, None, false, false),
        assistant_msg(true),
        tool_msg(7, None, false, false),
    ];
    let out = parsed(OP_LIVE_DIET, &live_input(5, 5, &msgs));
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(edits.len(), 1);
    assert_eq!(int(&edits[0], "index"), 2);
    assert_eq!(
        text(&edits[0], "text"),
        "[old tool result content cleared — 6 chars; re-read /z/p.txt]"
    );

    // No path metadata -> idempotent re-run hint.
    let mut msgs2 = vec![user_msg()];
    msgs2.push(assistant_msg(true));
    msgs2.push(tool_msg(7, None, false, false));
    for _ in 2..=6 {
        msgs2.push(assistant_msg(true));
        msgs2.push(tool_msg(7, None, false, false));
    }
    let out = parsed(OP_LIVE_DIET, &live_input(5, 5, &msgs2));
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(
        text(&edits[0], "text"),
        "[old tool result content cleared — 7 chars; re-run only if idempotent]"
    );

    // Path is used verbatim (Kotlin resolved + trimmed it already); unicode
    // survives.
    let mut msgs3 = vec![user_msg()];
    msgs3.push(assistant_msg(true));
    msgs3.push(tool_msg(7, Some("/tmp/тест.txt"), false, false));
    for _ in 2..=6 {
        msgs3.push(assistant_msg(true));
        msgs3.push(tool_msg(7, None, false, false));
    }
    let out = parsed(OP_LIVE_DIET, &live_input(5, 5, &msgs3));
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert!(text(&edits[0], "text").contains("re-read /tmp/тест.txt]"));
}

#[test]
fn live_diet_protocol_validates_metadata_bounds_and_path_shape() {
    // Negative text length.
    let bad_len = live_input(5, 5, &[user_msg(), tool_msg(-1, None, false, false)]);
    assert_eq!(
        run(OP_LIVE_DIET, bad_len.as_bytes()).unwrap_err(),
        ContextError::BadInput("textLen")
    );

    // Paths are already resolved Kotlin-side; the native boundary still
    // refuses empty / newline / >300 UTF-16 unit paths instead of emitting a
    // broken stub.
    for bad_path in [
        "".to_string(),
        "/a\nb".to_string(),
        "/a\rb".to_string(),
        format!("/{}", "a".repeat(300)),
    ] {
        let input = live_input(
            5,
            5,
            &[user_msg(), tool_msg(7, Some(&bad_path), false, false)],
        );
        assert_eq!(
            run(OP_LIVE_DIET, input.as_bytes()).unwrap_err(),
            ContextError::BadInput("path"),
            "path {bad_path:?}"
        );
    }
    // Exactly 300 UTF-16 units is allowed.
    let ok_path = format!("/{}", "a".repeat(299));
    let input = live_input(
        5,
        5,
        &[user_msg(), tool_msg(7, Some(&ok_path), false, false)],
    );
    let out = parsed(OP_LIVE_DIET, &input);
    assert_eq!(int(&out, "resultCharsBefore"), 7);
}

#[test]
fn live_diet_empty_and_five_groups_and_keep_zero() {
    let out = parsed(OP_LIVE_DIET, r#"{"messages":[]}"#);
    assert_eq!(int(&out, "groupsTotal"), 0);
    assert_eq!(int(&out, "groupsKept"), 0);
    assert_eq!(int(&out, "cleared"), 0);
    assert_eq!(int(&out, "resultCharsBefore"), 0);
    assert_eq!(int(&out, "resultCharsAfter"), 0);
    assert!(out.get("edits").unwrap().as_array().unwrap().is_empty());

    let mut msgs = vec![user_msg()];
    for _ in 1..=5 {
        msgs.push(assistant_msg(true));
        msgs.push(tool_msg(11, None, false, false));
    }
    let out = parsed(OP_LIVE_DIET, &live_input(5, 10, &msgs));
    assert_eq!(int(&out, "groupsTotal"), 5);
    assert_eq!(int(&out, "groupsKept"), 5);
    assert_eq!(int(&out, "cleared"), 0);
    assert_eq!(int(&out, "keptOld"), 0);
    assert_eq!(int(&out, "resultCharsBefore"), 55);

    // keep=0 with a group is refused (Kotlin reference throws there too).
    let one_group = live_input(
        0,
        10,
        &[
            user_msg(),
            assistant_msg(true),
            tool_msg(11, None, false, false),
        ],
    );
    assert_eq!(
        run(OP_LIVE_DIET, one_group.as_bytes()).unwrap_err(),
        ContextError::BadInput("keepRecentGroups")
    );
}

// ---- image diet ----

fn image_part(len: i32, path: Option<&str>) -> String {
    format!(
        "{{\"kind\":\"IMAGE_DATA\",\"dataLen\":{len},\"linuxPath\":{}}}",
        path.map(q).unwrap_or_else(|| "null".to_string())
    )
}

fn tool_result_part(len: i32, path: Option<&str>) -> String {
    format!(
        "{{\"kind\":\"TOOL_RESULT\",\"hasImage\":true,\"imageDataLen\":{len},\"imageLinuxPath\":{}}}",
        path.map(q).unwrap_or_else(|| "null".to_string())
    )
}

fn image_msg(parts: &[String]) -> String {
    format!("{{\"contentParts\":[{}]}}", parts.join(","))
}

fn image_input(keep: i32, current: i32, messages: &[String]) -> String {
    format!(
        "{{\"keepRecentImages\":{keep},\"currentImageCount\":{current},\"messages\":[{}]}}",
        messages.join(",")
    )
}

fn shot(id: i32) -> String {
    image_msg(&[tool_result_part(
        8,
        Some(&format!("/var/minis/browser/shot_{id}.jpg")),
    )])
}

#[test]
fn image_diet_keeps_five_and_elides_oldest_with_paths() {
    let msgs: Vec<String> = (1..=7).map(shot).collect();
    let out = parsed(OP_IMAGE_DIET, &image_input(5, 0, &msgs));
    assert_eq!(int(&out, "imagesTotal"), 7);
    assert_eq!(int(&out, "imagesKept"), 5);
    assert_eq!(int(&out, "imagesElided"), 2);
    assert_eq!(int(&out, "currentImagesKept"), 1);
    assert_eq!(int(&out, "bytesElided"), 16);
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(edits.len(), 2);
    assert_eq!(int(&edits[0], "msg"), 0);
    assert_eq!(int(&edits[0], "part"), 0);
    assert_eq!(text(&edits[0], "kind"), "TOOL_RESULT");
    assert_eq!(int(&edits[0], "bytes"), 8);
    assert_eq!(
        text(&edits[0], "placeholder"),
        "[old image elided to fit the wire image-count diet — 1 KB inline image removed; \
         original at /var/minis/browser/shot_1.jpg — re-fetch with `read_image \
         /var/minis/browser/shot_1.jpg` if needed]"
    );
    assert_eq!(int(&edits[1], "msg"), 1);
    assert!(text(&edits[1], "placeholder").contains("shot_2.jpg"));
}

#[test]
fn image_diet_keep_three_external_current_and_current_message_protection() {
    // 5 history images, 3 keep, 2 current-turn imageParts outside the history.
    let msgs: Vec<String> = (1..=5).map(shot).collect();
    let out = parsed(OP_IMAGE_DIET, &image_input(3, 2, &msgs));
    assert_eq!(int(&out, "imagesTotal"), 7);
    assert_eq!(int(&out, "imagesKept"), 3);
    assert_eq!(int(&out, "imagesElided"), 4);
    // external 2 + the last history message's 1 slot.
    assert_eq!(int(&out, "currentImagesKept"), 3);
    assert_eq!(int(&out, "bytesElided"), 32);
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(
        edits.iter().map(|e| int(e, "msg")).collect::<Vec<_>>(),
        vec![0, 1, 2, 3]
    );

    // Current (last) message carries 4 images, keep 3 -> all 3 older elided,
    // the last message untouched even though it alone exceeds the budget.
    let mut msgs2: Vec<String> = (1..=3).map(shot).collect();
    msgs2.push(image_msg(&[
        image_part(10, Some("/var/minis/current_1.png")),
        image_part(11, Some("/var/minis/current_2.png")),
        image_part(12, Some("/var/minis/current_3.png")),
        image_part(13, Some("/var/minis/current_4.png")),
    ]));
    let out = parsed(OP_IMAGE_DIET, &image_input(3, 0, &msgs2));
    assert_eq!(int(&out, "imagesTotal"), 7);
    assert_eq!(int(&out, "imagesKept"), 4);
    assert_eq!(int(&out, "imagesElided"), 3);
    assert_eq!(int(&out, "currentImagesKept"), 4);
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(
        edits.iter().map(|e| int(e, "msg")).collect::<Vec<_>>(),
        vec![0, 1, 2]
    );
}

#[test]
fn image_diet_pathless_standalone_fits_and_empty() {
    // pathless ImageData becomes an IMAGE_DATA edit with the re-attach hint.
    let msgs = vec![
        image_msg(&[image_part(1, None)]),
        image_msg(&[tool_result_part(2, Some("/cur.png"))]),
    ];
    let out = parsed(OP_IMAGE_DIET, &image_input(1, 0, &msgs));
    assert_eq!(int(&out, "imagesElided"), 1);
    let edits = out.get("edits").unwrap().as_array().unwrap();
    assert_eq!(text(&edits[0], "kind"), "IMAGE_DATA");
    assert!(text(&edits[0], "placeholder").contains("original path unknown"));
    assert!(text(&edits[0], "placeholder").contains("re-attach"));
    assert!(text(&edits[0], "placeholder").starts_with(
        "[old image elided to fit the wire image-count diet — 1 KB inline image removed"
    ));

    // 5 images fit: no edits, same counters as Kotlin.
    let fits: Vec<String> = (1..=5).map(shot).collect();
    let out = parsed(OP_IMAGE_DIET, &image_input(5, 0, &fits));
    assert_eq!(int(&out, "imagesTotal"), 5);
    assert_eq!(int(&out, "imagesKept"), 5);
    assert_eq!(int(&out, "imagesElided"), 0);
    assert_eq!(int(&out, "currentImagesKept"), 1);
    assert_eq!(int(&out, "bytesElided"), 0);
    assert!(out.get("edits").unwrap().as_array().unwrap().is_empty());

    // No slots at all, external current-turn images only.
    let out = parsed(
        OP_IMAGE_DIET,
        &image_input(5, 2, &[image_msg(&[r#"{"kind":"TEXT"}"#.to_string()])]),
    );
    assert_eq!(int(&out, "imagesTotal"), 2);
    assert_eq!(int(&out, "imagesKept"), 2);
    assert_eq!(int(&out, "imagesElided"), 0);
    assert_eq!(int(&out, "currentImagesKept"), 2);
    assert_eq!(int(&out, "bytesElided"), 0);

    let out = parsed(OP_IMAGE_DIET, r#"{"messages":[]}"#);
    assert_eq!(int(&out, "imagesTotal"), 0);
    assert_eq!(int(&out, "imagesKept"), 0);
    assert_eq!(int(&out, "imagesElided"), 0);
    assert_eq!(int(&out, "currentImagesKept"), 0);
}

// ---- protocol / parser ----

#[test]
fn protocol_refuses_malformed_and_unknown_inputs() {
    assert_eq!(run(99, b"{}").unwrap_err(), ContextError::BadOp(99));
    assert_eq!(
        run(OP_ESTIMATE, &[0xFF, 0xFE]).unwrap_err(),
        ContextError::BadUtf8
    );
    assert_eq!(
        run(OP_ESTIMATE, b"not json").unwrap_err(),
        ContextError::BadJson
    );
    assert_eq!(
        run(OP_ESTIMATE, b"{\"chars\":1} x").unwrap_err(),
        ContextError::BadJson
    );
    assert_eq!(
        run(OP_ESTIMATE, b"[]").unwrap_err(),
        ContextError::BadInput("root")
    );
    assert_eq!(
        run(OP_ESTIMATE, b"{}").unwrap_err(),
        ContextError::BadInput("chars")
    );
    assert_eq!(
        run(OP_ESTIMATE, b"{\"chars\":1.5}").unwrap_err(),
        ContextError::BadInput("chars")
    );
    assert_eq!(
        run(OP_BUDGET, b"{}").unwrap_err(),
        ContextError::BadInput("window")
    );
    assert_eq!(
        run(OP_POLICY, b"{}").unwrap_err(),
        ContextError::BadInput("contextWindow")
    );
    assert_eq!(
        run(OP_LIVE_DIET, b"{}").unwrap_err(),
        ContextError::BadInput("messages")
    );
    assert_eq!(
        run(OP_LIVE_DIET, br#"{"messages":[{"role":"NOPE"}]}"#).unwrap_err(),
        ContextError::BadInput("role")
    );
    assert_eq!(
        run(
            OP_IMAGE_DIET,
            br#"{"messages":[{"contentParts":[{"kind":"NOPE"}]}]}"#
        )
        .unwrap_err(),
        ContextError::BadInput("part.kind")
    );
    assert_eq!(
        run(
            OP_IMAGE_DIET,
            br#"{"messages":[{"contentParts":[{"kind":"IMAGE_DATA","dataLen":-1}]}]}"#
        )
        .unwrap_err(),
        ContextError::BadInput("dataLen")
    );
}

#[test]
fn json_parser_is_strict_and_matches_expected_basics() {
    assert!(json::parse("01").is_err());
    assert!(json::parse("[1,]").is_err());
    assert!(json::parse("\"\\uD83D\"").is_err()); // lone high surrogate
    assert!(json::parse("\"\\uDE00\"").is_err()); // lone low surrogate
    assert!(json::parse("{\"a\":1,}").is_err());
    assert!(json::parse("{\"a\":1} trailing").is_err());
    let v = json::parse(r#"{"a":"\/ \"q\" \\ \n \u00e9 \uD83D\uDE00","a":2}"#).unwrap();
    assert_eq!(v.get("a").and_then(|x| x.as_i64()), Some(2)); // last duplicate wins
    let v = json::parse(r#"["\uD83D\uDE00", "\/"]"#).unwrap();
    let arr = v.as_array().unwrap();
    assert_eq!(arr[0].as_str(), Some("😀"));
    assert_eq!(arr[1].as_str(), Some("/"));
}

#[test]
fn canonical_writer_escapes_like_the_kotlin_codec() {
    let mut out = Vec::new();
    json::write_string(&mut out, "a/b \"q\" \\ \n\u{1} 😀");
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "\"a/b \\\"q\\\" \\\\ \\n\\u0001 😀\""
    );
}
