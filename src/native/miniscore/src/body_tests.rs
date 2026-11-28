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
