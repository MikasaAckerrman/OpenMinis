//! [W3-A2] Golden pins: the renderer's output must be byte-compatible with
//! the org.json tree the Kotlin loop builds (verified against real shapes
//! from the app's wire: text parts, tool_use with wire-cache args, tool
//! results with images, user attachments, escaped text).

use super::body::*;

fn u32le(v: u32) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}
fn field(s: &str) -> Vec<u8> {
    let mut v = u32le(s.len() as u32);
    v.extend_from_slice(s.as_bytes());
    v
}

#[test]
fn empty_messages() {
    let mut rec = u32le(0);
    assert_eq!(render_messages_openai(&rec).unwrap(), b"[]");
}

#[test]
fn user_text_message_with_escapes() {
    // content carries newline, quote, backslash, tab, control char
    let text = "line1\nline2 \"q\" \\path\t\u{1}end";
    let mut rec = u32le(1);
    rec.push(1); // user
    rec.push(1); // one part
    rec.push(0); // text
    rec.extend(field(text));
    let out = render_messages_openai(&rec).unwrap();
    let expected = concat!(
        "[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"",
        "line1\\nline2 \\\"q\\\" \\\\path\\t\\u0001end\"}]}]",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn assistant_tool_use_args_verbatim() {
    // args come from the wire cache ALREADY-ESCAPED: {"path":"/a"} must be
    // emitted verbatim (no double-escaping).
    let args = "{\"path\":\"/a\"}";
    let mut rec = u32le(1);
    rec.push(2); // assistant
    rec.push(1);
    rec.push(1); // tool_use
    let mut payload = field("call_9");
    payload.extend(field("file_read"));
    payload.extend(field(args));
    rec.extend(u32le(payload.len() as u32));
    rec.extend(payload);
    let out = render_messages_openai(&rec).unwrap();
    let expected = "[{\"role\":\"assistant\",\"content\":[{\"type\":\"function\",\"id\":\"call_9\",\"function\":{\"name\":\"file_read\",\"arguments\":{\"path\":\"/a\"}}}]}]";
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn tool_result_with_image_attachment() {
    let mut rec = u32le(1);
    rec.push(1); // user role carries tool results in this app's history
    rec.push(1);
    rec.push(2); // tool_result_text
    let mut payload = field("call_9");
    payload.extend(field("done, 3 matches"));
    payload.push(1); // image attached
    payload.extend(field("image/jpeg"));
    payload.extend(field("QkFTRTY0")); // "BASE64"
    rec.extend(u32le(payload.len() as u32));
    rec.extend(payload);
    let out = render_messages_openai(&rec).unwrap();
    let expected = "[{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"call_9\",\"content\":[{\"type\":\"text\",\"text\":\"done, 3 matches\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,QkFTRTY0\"}}]}]}]";
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn bare_image_and_truncated_records() {
    // bare image part
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(1);
    rec.push(3);
    let mut img_payload = field("image/png");
    img_payload.extend(field("aGk="));
    rec.extend(u32le(img_payload.len() as u32));
    rec.extend(img_payload);
    let out = render_messages_openai(&rec).unwrap();
    assert!(String::from_utf8(out).unwrap().contains("\"url\":\"data:image/png;base64,aGk=\""));

    // truncated record stream → error, never garbage
    let err = render_messages_openai(&rec[..4]).unwrap_err();
    assert_eq!(err, RenderError::Truncated);
    // unknown role → error
    let mut bad = u32le(1);
    bad.push(9);
    bad.push(0);
    assert_eq!(render_messages_openai(&bad).unwrap_err(), RenderError::BadRole(9));
}

#[test]
fn multi_message_mixed() {
    let mut rec = u32le(2);
    // system, text
    rec.push(0);
    rec.push(1);
    rec.push(0);
    rec.extend(field("You are Minis."));
    // assistant, tool_use
    rec.push(2);
    rec.push(1);
    rec.push(1);
    let mut payload = field("c1");
    payload.extend(field("shell_execute"));
    payload.extend(field("{}"));
    rec.extend(u32le(payload.len() as u32));
    rec.extend(payload);
    let out = render_messages_openai(&rec).unwrap();
    let expected = "[{\"role\":\"system\",\"content\":[{\"type\":\"text\",\"text\":\"You are Minis.\"}]},{\"role\":\"assistant\",\"content\":[{\"type\":\"function\",\"id\":\"c1\",\"function\":{\"name\":\"shell_execute\",\"arguments\":{}}}]}]";
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

// ---- [W3-A2b] full-body goldens: byte-compat with the org.json body ----

fn i64le(v: i64) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}

#[test]
fn full_body_golden_params_in_insertion_order() {
    // Mirrors buildRequestBody's body.put order exactly (org.json preserves
    // insertion order — the byte contract the renderer pins).
    let mut hdr = u32le(8);
    hdr.push(0);
    hdr.extend(field("minis-test")); // model
    hdr.push(2);
    hdr.extend(i64le(4096)); // max_completion_tokens
    hdr.push(3);
    hdr.push(1); // stream = true
    hdr.push(4);
    hdr.extend(field("0.7")); // temperature — VERBATIM token (numberToString)
    hdr.push(5);
    hdr.push(1); // stream_options.include_usage
    hdr.push(8);
    hdr.extend(field("thinking"));
    hdr.extend(field("{\"type\":\"enabled\",\"reasoning_effort\":\"high\"}"));
    hdr.push(6);
    hdr.extend(field("[{\"type\":\"function\",\"function\":{\"name\":\"file_read\"}}]"));
    hdr.push(7);
    hdr.extend(field("auto")); // tool_choice
    let mut msg = u32le(1);
    msg.push(0);
    msg.push(1);
    msg.push(0);
    msg.extend(field("You are Minis."));
    let out = render_body_openai(&hdr, &msg).unwrap();
    let expected = concat!(
        "{\"model\":\"minis-test\",\"max_completion_tokens\":4096,\"stream\":true,",
        "\"temperature\":0.7,\"stream_options\":{\"include_usage\":true},",
        "\"thinking\":{\"type\":\"enabled\",\"reasoning_effort\":\"high\"},",
        "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"file_read\"}}],",
        "\"tool_choice\":\"auto\",",
        "\"messages\":[{\"role\":\"system\",\"content\":[{\"type\":\"text\",\"text\":\"You are Minis.\"}]}]}",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn minimal_body_and_zero_params_edge() {
    let mut hdr = u32le(2);
    hdr.push(0);
    hdr.extend(field("m"));
    hdr.push(3);
    hdr.push(0); // stream = false
    let out = render_body_openai(&hdr, &u32le(0)).unwrap();
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "{\"model\":\"m\",\"stream\":false,\"messages\":[]}"
    );
    // zero params → messages still last, no leading comma
    let out = render_body_openai(&u32le(0), &u32le(0)).unwrap();
    assert_eq!(String::from_utf8(out).unwrap(), "{\"messages\":[]}");
}

#[test]
fn custom_str_value_is_escaped() {
    let mut hdr = u32le(1);
    hdr.push(9);
    hdr.extend(field("reasoning_effort"));
    hdr.extend(field("hi\"gh\n"));
    let out = render_body_openai(&hdr, &u32le(0)).unwrap();
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "{\"reasoning_effort\":\"hi\\\"gh\\n\",\"messages\":[]}"
    );
}

#[test]
fn body_errors_never_garbage() {
    // truncated header (declares 3 params, none present)
    assert_eq!(
        render_body_openai(&u32le(3), &u32le(0)).unwrap_err(),
        RenderError::Truncated
    );
    // unknown kind byte
    let mut hdr = u32le(1);
    hdr.push(42);
    assert_eq!(
        render_body_openai(&hdr, &u32le(0)).unwrap_err(),
        RenderError::BadHeaderKind(42)
    );
    // temperature token with a comma → rejected, never emitted
    let mut hdr = u32le(1);
    hdr.push(4);
    hdr.extend(field("0,7"));
    assert_eq!(
        render_body_openai(&hdr, &u32le(0)).unwrap_err(),
        RenderError::BadNumberToken
    );
    // stream value not 0/1
    let mut hdr = u32le(1);
    hdr.push(3);
    hdr.push(7);
    assert_eq!(
        render_body_openai(&hdr, &u32le(0)).unwrap_err(),
        RenderError::BadHeaderKind(7)
    );
}
