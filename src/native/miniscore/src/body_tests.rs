//! [W3-A2c] Golden pins: the renderer's output must match the openai-chat JSON
//! that `buildRequestBody` serializes today (OpenAIProvider.kt:1644–2002) —
//! string contents, role-specific records, verbatim header splice, escapes.

use super::body::*;

fn u16le(v: u16) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}
fn u32le(v: u32) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}
fn i64le(v: i64) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}
fn field(s: &str) -> Vec<u8> {
    let mut v = u32le(s.len() as u32);
    v.extend_from_slice(s.as_bytes());
    v
}

#[test]
fn empty_messages() {
    assert_eq!(render_messages_openai(&u32le(0)).unwrap(), b"[]");
    // empty stream is not a valid record stream: count itself is truncated
    assert_eq!(render_messages_openai(&[]).unwrap_err(), RenderError::Truncated);
}

#[test]
fn system_text_is_a_plain_string() {
    let text = "line1\nline2 \"q\" \\path\t\u{1}end";
    let mut rec = u32le(1);
    rec.push(0); // system
    rec.extend(field(text));
    let out = render_messages_openai(&rec).unwrap();
    let expected = concat!(
        "[{\"role\":\"system\",\"content\":\"",
        "line1\\nline2 \\\"q\\\" \\\\path\\t\\u0001end\"}]",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn user_text_and_parts() {
    // string content
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(0); // mode string
    rec.extend(field("hi \"there\""));
    let out = render_messages_openai(&rec).unwrap();
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "[{\"role\":\"user\",\"content\":\"hi \\\"there\\\"\"}]"
    );

    // content parts keep SOURCE order: text, then image_url
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(1); // mode parts
    rec.extend(u16le(2));
    rec.push(0); // text part
    rec.extend(field("look"));
    rec.push(1); // image part
    rec.extend(field("data:image/jpeg;base64,QkFTRTY0"));
    let out = render_messages_openai(&rec).unwrap();
    let expected = concat!(
        "[{\"role\":\"user\",\"content\":[",
        "{\"type\":\"text\",\"text\":\"look\"},",
        "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,QkFTRTY0\"}}",
        "]}]",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn assistant_reasoning_content_and_tool_calls() {
    // args is JSON TEXT and rides as an escaped STRING (wire contract).
    let mut rec = u32le(1);
    rec.push(2); // assistant
    rec.push(7); // content | reasoning | tool_calls
    rec.extend(field("why \"x\""));
    rec.extend(field("done"));
    rec.extend(u16le(1));
    rec.extend(field("c1"));
    rec.extend(field("file_read"));
    rec.extend(field("{\"path\":\"/a\"}"));
    let out = render_messages_openai(&rec).unwrap();
    let expected = concat!(
        "[{\"role\":\"assistant\",",
        "\"reasoning_content\":\"why \\\"x\\\"\",",
        "\"content\":\"done\",",
        "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":",
        "{\"name\":\"file_read\",\"arguments\":\"{\\\"path\\\":\\\"/a\\\"}\"}}]}]",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);

    // no flags → bare assistant row, still valid JSON
    let mut rec = u32le(1);
    rec.push(2);
    rec.push(0);
    assert_eq!(
        String::from_utf8(render_messages_openai(&rec).unwrap()).unwrap(),
        "[{\"role\":\"assistant\"}]"
    );
}

#[test]
fn tool_message_name_optional() {
    let mut rec = u32le(2);
    rec.push(3);
    rec.extend(field("c1"));
    rec.push(0); // no name
    rec.extend(field("ok"));
    rec.push(3);
    rec.extend(field("c2"));
    rec.push(1);
    rec.extend(field("shell_execute"));
    rec.extend(field("out\n"));
    let out = render_messages_openai(&rec).unwrap();
    let expected = concat!(
        "[{\"role\":\"tool\",\"tool_call_id\":\"c1\",\"content\":\"ok\"},",
        "{\"role\":\"tool\",\"tool_call_id\":\"c2\",\"name\":\"shell_execute\",",
        "\"content\":\"out\\n\"}]",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn multi_message_mixed() {
    let mut rec = u32le(3);
    rec.push(0);
    rec.extend(field("You are Minis."));
    rec.push(2); // assistant, no flags
    rec.push(0);
    rec.push(3); // tool
    rec.extend(field("c1"));
    rec.push(0);
    rec.extend(field("r"));
    assert_eq!(
        String::from_utf8(render_messages_openai(&rec).unwrap()).unwrap(),
        "[{\"role\":\"system\",\"content\":\"You are Minis.\"},{\"role\":\"assistant\"},\
         {\"role\":\"tool\",\"tool_call_id\":\"c1\",\"content\":\"r\"}]"
    );
}

#[test]
fn message_errors_never_garbage() {
    // truncated right after msg_count
    let mut rec = u32le(1);
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::Truncated);
    // unknown role
    rec.push(9);
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadRole(9));
    // unknown user mode
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(2);
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadPartKind(2));
    // unknown part kind (record carries the length field, then the kind is refused)
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(1);
    rec.extend(u16le(1));
    rec.push(7);
    rec.extend(u32le(0));
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadPartKind(7));
    // unknown assistant flag bit
    let mut rec = u32le(1);
    rec.push(2);
    rec.push(8);
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadPartKind(8));
    // tool has_name must be 0/1
    let mut rec = u32le(1);
    rec.push(3);
    rec.extend(field("c1"));
    rec.push(2);
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadPartKind(2));
    // a raw image payload that could break JSON is refused, never spliced
    let mut rec = u32le(1);
    rec.push(1);
    rec.push(1);
    rec.extend(u16le(1));
    rec.push(1);
    rec.extend(field("data:x;base64,\""));
    assert_eq!(render_messages_openai(&rec).unwrap_err(), RenderError::BadPartKind(1));
}

// ---- [W3-A2b/A2c] full-body goldens ----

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
    msg.extend(field("You are Minis."));
    let out = render_body_openai(&hdr, &msg).unwrap();
    let expected = concat!(
        "{\"model\":\"minis-test\",\"max_completion_tokens\":4096,\"stream\":true,",
        "\"temperature\":0.7,\"stream_options\":{\"include_usage\":true},",
        "\"thinking\":{\"type\":\"enabled\",\"reasoning_effort\":\"high\"},",
        "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"file_read\"}}],",
        "\"tool_choice\":\"auto\",",
        "\"messages\":[{\"role\":\"system\",\"content\":\"You are Minis.\"}]}",
    );
    assert_eq!(String::from_utf8(out).unwrap(), expected);
}

#[test]
fn header_verbatim_kind_splices_members() {
    // One verbatim member block (the org.json header before `messages`).
    let mut hdr = u32le(1);
    hdr.push(10);
    hdr.extend(field("\"model\":\"m\",\"stream\":true"));
    assert_eq!(
        String::from_utf8(render_body_openai(&hdr, &u32le(0)).unwrap()).unwrap(),
        "{\"model\":\"m\",\"stream\":true,\"messages\":[]}"
    );

    // Mixed with structured params: order preserved, commas exact.
    let mut hdr = u32le(3);
    hdr.push(0);
    hdr.extend(field("a"));
    hdr.push(10);
    hdr.extend(field("\"temperature\":0.2"));
    hdr.push(3);
    hdr.push(1);
    assert_eq!(
        String::from_utf8(render_body_openai(&hdr, &u32le(0)).unwrap()).unwrap(),
        "{\"model\":\"a\",\"temperature\":0.2,\"stream\":true,\"messages\":[]}"
    );

    // Empty verbatim block is a no-op — no stray comma.
    let mut hdr = u32le(1);
    hdr.push(10);
    hdr.extend(field(""));
    assert_eq!(
        String::from_utf8(render_body_openai(&hdr, &u32le(0)).unwrap()).unwrap(),
        "{\"messages\":[]}"
    );

    // Declared length longer than the payload → truncated, never partial JSON.
    let mut hdr = u32le(1);
    hdr.push(10);
    hdr.extend(u32le(5));
    hdr.extend_from_slice(b"ab");
    assert_eq!(render_body_openai(&hdr, &u32le(0)).unwrap_err(), RenderError::Truncated);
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
