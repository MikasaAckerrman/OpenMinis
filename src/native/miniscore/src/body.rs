//! [W3-A2c] One-pass rendering of the OpenAI chat-completions request body from
//! a COMPACT RECORD STREAM — the shapes match what the production
//! `buildRequestBody` emits today (OpenAIProvider.kt:1644–2002).
//!
//! Kotlin builds the record stream with plain byte writes (no JSON tree, no
//! escapes — this module owns ALL JSON escaping), then a single call renders
//! the body. The header rides as ONE VERBATIM member block (kind 10): Kotlin
//! serializes the org.json header before `messages` is added and hands the
//! member list over already-escaped, so thinking params / extra body / tools
//! keep one source of truth and cannot diverge between languages.
//!
//! Record format (little-endian, length-prefixed) — v2, role-specific:
//!
//! Header stream:
//!   u32 param_count
//!   per param:
//!     u8 kind:
//!       0 model                 u32 len, utf8  → "model":"<escaped>"
//!       1 max_tokens            i64 LE        → "max_tokens":N
//!       2 max_completion_tokens i64 LE        → "max_completion_tokens":N
//!       3 stream                u8 0/1        → "stream":true|false
//!       4 temperature           u32 len, VERBATIM number token (charset-checked)
//!       5 stream_options_include_usage u8 0/1 → "stream_options":{"include_usage":…}
//!       6 tools                 u32 len, VERBATIM JSON (wire cache)
//!       7 tool_choice           u32 len, utf8  → "tool_choice":"<escaped>"
//!       8 custom_json           u32 klen, key, u32 vlen, VERBATIM value
//!       9 custom_str            u32 klen, key, u32 vlen, utf8 (escaped here)
//!      10 header_verbatim       u32 len, raw member bytes:
//!                               Kotlin's `body.toString()` WITHOUT the outer
//!                               braces (comma-separated members, already
//!                               escaped). len 0 is a no-op. Spliced verbatim.
//!
//! Messages stream:
//!   u32 msg_count
//!   per message:
//!     u8 role: 0=system 1=user 2=assistant 3=tool
//!     role 0 system:    u32 len, text → {"role":"system","content":"<esc>"}
//!     role 1 user:      u8 mode
//!                         0: u32 len, text → {"role":"user","content":"<esc>"}
//!                         1: u16 n, parts (content array, SOURCE ORDER):
//!                              u8 kind 0 text:      u32 len, text
//!                              u8 kind 1 image_url: u32 len, full data URI
//!                                ("data:<mime>;base64,<b64>" — raw-safe ASCII,
//!                                 emitted verbatim; quotes/backslashes refuse)
//!     role 2 assistant: u8 flags (bit0 content, bit1 reasoning_content,
//!                                bit2 tool_calls; other bits refuse)
//!                         bit1: u32 len, text  → ,"reasoning_content":"<esc>"
//!                         bit0: u32 len, text  → ,"content":"<esc>"
//!                         bit2: u16 n, calls:
//!                               u32 id_len, id, u32 name_len, name,
//!                               u32 args_len, args (JSON text → escaped string)
//!                               → ,"tool_calls":[{"id":"…","type":"function",
//!                                  "function":{"name":"…","arguments":"<esc>"}}]
//!     role 3 tool:      u32 id_len, id; u8 has_name; [u32 name_len, name];
//!                       u32 content_len, content
//!                       → {"role":"tool","tool_call_id":"…"[,"name":"…"],
//!                          "content":"<esc>"}

#[derive(Debug, PartialEq)]
pub enum RenderError {
    Truncated,
    BadRole(u8),
    /// Message-scoped kind byte is not one this module knows (user mode, part
    /// kind, assistant flags, tool has_name). Also refuses raw image payloads
    /// that could break JSON.
    BadPartKind(u8),
    /// Header record stream: unknown param kind or bad boolean value.
    BadHeaderKind(u8),
    /// Header record stream: the verbatim temperature token contains
    /// characters that cannot appear in a JSON number — refuse, never emit.
    BadNumberToken,
}

/// Escape a UTF-8 string into JSON string CONTENT (no surrounding quotes),
/// single pass, \uXXXX for control chars — byte-for-byte compatible with
/// org.json's escaping for the inputs the app sends (see golden tests).
///
/// [review-F1] Android's org.json is NOT the RFC-minimal writer: libcore
/// `JSONStringer.string` sends '"' (34), '/' (47) and '\' (92) through one
/// branch that emits a backslash before the character. The legacy body under
/// comparison is produced by `JSONObject.toString()`, so every '/' — paths in
/// tool arguments, `data:image/jpeg;base64,...` URLs, base64 payloads — must
/// be escaped here too, or the wire bytes differ from the legacy strings on
/// every real request. RFC 8259 makes this optional; Android's choice is the
/// reference.
pub fn json_escape_into(out: &mut Vec<u8>, s: &str) {
    for c in s.chars() {
        match c {
            '"' => out.extend_from_slice(b"\\\""),
            '\\' => out.extend_from_slice(b"\\\\"),
            '/' => out.extend_from_slice(b"\\/"),
            '\n' => out.extend_from_slice(b"\\n"),
            '\r' => out.extend_from_slice(b"\\r"),
            '\t' => out.extend_from_slice(b"\\t"),
            '\u{08}' => out.extend_from_slice(b"\\b"),
            '\u{0C}' => out.extend_from_slice(b"\\f"),
            c if (c as u32) < 0x20 => {
                out.extend_from_slice(format!("\\u{:04x}", c as u32).as_bytes());
            }
            c => {
                let mut buf = [0u8; 4];
                out.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
            }
        }
    }
}

/// Raw (already-escaped) payload safety: printable ASCII without `"` or `\`.
/// Data URIs (`data:<mime>;base64,<b64>`) are made of these by construction.
fn raw_json_safe(b: &[u8]) -> bool {
    b.iter().all(|&x| x >= 0x20 && x != b'"' && x != b'\\')
}

struct Cursor<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Cursor<'a> {
    fn u8(&mut self) -> Result<u8, RenderError> {
        if self.i >= self.b.len() {
            return Err(RenderError::Truncated);
        }
        let v = self.b[self.i];
        self.i += 1;
        Ok(v)
    }
    fn u16(&mut self) -> Result<u16, RenderError> {
        if self.i + 2 > self.b.len() {
            return Err(RenderError::Truncated);
        }
        let v = u16::from_le_bytes([self.b[self.i], self.b[self.i + 1]]);
        self.i += 2;
        Ok(v)
    }
    fn u32(&mut self) -> Result<u32, RenderError> {
        if self.i + 4 > self.b.len() {
            return Err(RenderError::Truncated);
        }
        let v = u32::from_le_bytes([
            self.b[self.i],
            self.b[self.i + 1],
            self.b[self.i + 2],
            self.b[self.i + 3],
        ]);
        self.i += 4;
        Ok(v)
    }
    fn i64(&mut self) -> Result<i64, RenderError> {
        if self.i + 8 > self.b.len() {
            return Err(RenderError::Truncated);
        }
        let mut b = [0u8; 8];
        b.copy_from_slice(&self.b[self.i..self.i + 8]);
        self.i += 8;
        Ok(i64::from_le_bytes(b))
    }
    fn bytes(&mut self, n: usize) -> Result<&'a [u8], RenderError> {
        if self.i + n > self.b.len() {
            return Err(RenderError::Truncated);
        }
        let s = &self.b[self.i..self.i + n];
        self.i += n;
        Ok(s)
    }
    fn take_str(&mut self, n: usize) -> Result<&'a str, RenderError> {
        let b = self.bytes(n)?;
        std::str::from_utf8(b).map_err(|_| RenderError::Truncated)
    }
}

/// Render the `messages` array (openai-chat dialect). Output is a complete
/// JSON array literal; golden tests pin the exact bytes.
pub fn render_messages_openai(records: &[u8]) -> Result<Vec<u8>, RenderError> {
    let mut out = Vec::with_capacity(records.len() * 2 + 16);
    write_messages_array(&mut out, records)?;
    Ok(out)
}

/// Length-prefixed UTF-8 payload, escaped into the output (no quotes added).
fn write_escaped_payload(c: &mut Cursor<'_>, out: &mut Vec<u8>) -> Result<(), RenderError> {
    let n = c.u32()? as usize;
    let s = c.take_str(n)?;
    json_escape_into(out, s);
    Ok(())
}

/// Shared `messages` array writer — the standalone messages render and the
/// full-body render emit the same bytes from the same record stream.
fn write_messages_array(out: &mut Vec<u8>, records: &[u8]) -> Result<(), RenderError> {
    let mut c = Cursor { b: records, i: 0 };
    let msg_count = c.u32()? as usize;
    out.push(b'[');
    for m in 0..msg_count {
        if m > 0 {
            out.push(b',');
        }
        let role = c.u8()?;
        match role {
            0 => {
                out.extend_from_slice(b"{\"role\":\"system\",\"content\":\"");
                write_escaped_payload(&mut c, out)?;
                out.extend_from_slice(b"\"}");
            }
            1 => write_user(&mut c, out)?,
            2 => write_assistant(&mut c, out)?,
            3 => write_tool(&mut c, out)?,
            r => return Err(RenderError::BadRole(r)),
        }
    }
    // [review-F5] The record stream must end exactly here: a Kotlin counter
    // bug that emits MORE records than msg_count would otherwise render a
    // valid but silently truncated body — and ON has no shadow compare to
    // catch it.
    if c.i != records.len() {
        return Err(RenderError::Truncated);
    }
    out.push(b']');
    Ok(())
}

fn write_user(c: &mut Cursor<'_>, out: &mut Vec<u8>) -> Result<(), RenderError> {
    out.extend_from_slice(b"{\"role\":\"user\",\"content\":");
    match c.u8()? {
        0 => {
            out.push(b'"');
            write_escaped_payload(c, out)?;
            out.push(b'"');
        }
        1 => {
            let n = c.u16()? as usize;
            out.push(b'[');
            for p in 0..n {
                if p > 0 {
                    out.push(b',');
                }
                let kind = c.u8()?;
                let len = c.u32()? as usize;
                match kind {
                    0 => {
                        let text = c.take_str(len)?;
                        out.extend_from_slice(b"{\"type\":\"text\",\"text\":\"");
                        json_escape_into(out, text);
                        out.extend_from_slice(b"\"}");
                    }
                    1 => {
                        let url = c.bytes(len)?;
                        if !raw_json_safe(url) {
                            return Err(RenderError::BadPartKind(kind));
                        }
                        out.extend_from_slice(b"{\"type\":\"image_url\",\"image_url\":{\"url\":\"");
                        // [review-F1] Data URIs are ASCII by contract, but
                        // org.json escapes every '/' (the mime separator AND
                        // base64 slashes) — splice them escaped, not raw.
                        for &b in url {
                            if b == b'/' {
                                out.extend_from_slice(b"\\/");
                            } else {
                                out.push(b);
                            }
                        }
                        out.extend_from_slice(b"\"}}");
                    }
                    k => return Err(RenderError::BadPartKind(k)),
                }
            }
            out.push(b']');
        }
        mode => return Err(RenderError::BadPartKind(mode)),
    }
    out.push(b'}');
    Ok(())
}

const AS_CONTENT: u8 = 1;
const AS_REASONING: u8 = 2;
const AS_TOOL_CALLS: u8 = 4;

fn write_assistant(c: &mut Cursor<'_>, out: &mut Vec<u8>) -> Result<(), RenderError> {
    out.extend_from_slice(b"{\"role\":\"assistant\"");
    let flags = c.u8()?;
    if flags & !(AS_CONTENT | AS_REASONING | AS_TOOL_CALLS) != 0 {
        return Err(RenderError::BadPartKind(flags));
    }
    // Key order mirrors buildRequestBody: reasoning_content, content, tool_calls.
    if flags & AS_REASONING != 0 {
        out.extend_from_slice(b",\"reasoning_content\":\"");
        write_escaped_payload(c, out)?;
        out.push(b'"');
    }
    if flags & AS_CONTENT != 0 {
        out.extend_from_slice(b",\"content\":\"");
        write_escaped_payload(c, out)?;
        out.push(b'"');
    }
    if flags & AS_TOOL_CALLS != 0 {
        let n = c.u16()? as usize;
        out.extend_from_slice(b",\"tool_calls\":[");
        for k in 0..n {
            if k > 0 {
                out.push(b',');
            }
            out.extend_from_slice(b"{\"id\":\"");
            write_escaped_payload(c, out)?;
            out.extend_from_slice(b"\",\"type\":\"function\",\"function\":{\"name\":\"");
            write_escaped_payload(c, out)?;
            out.extend_from_slice(b"\",\"arguments\":\"");
            write_escaped_payload(c, out)?;
            out.extend_from_slice(b"\"}}");
        }
        out.push(b']');
    }
    out.push(b'}');
    Ok(())
}

fn write_tool(c: &mut Cursor<'_>, out: &mut Vec<u8>) -> Result<(), RenderError> {
    out.extend_from_slice(b"{\"role\":\"tool\",\"tool_call_id\":\"");
    write_escaped_payload(c, out)?;
    out.push(b'"');
    match c.u8()? {
        0 => {}
        1 => {
            out.extend_from_slice(b",\"name\":\"");
            write_escaped_payload(c, out)?;
            out.push(b'"');
        }
        v => return Err(RenderError::BadPartKind(v)),
    }
    out.extend_from_slice(b",\"content\":\"");
    write_escaped_payload(c, out)?;
    out.extend_from_slice(b"\"}");
    Ok(())
}

// ---------------------------------------------------------------------------
// [W3-A2b/A2c] Full-body render: header params (or ONE verbatim member block)
// plus messages in one pass — no JSONObject tree on the wire path.
//
// Kotlin emits the header with params IN INSERTION ORDER. Values the JVM owns
// byte-exactly ride VERBATIM: temperature from numberToString (Java owns float
// formatting), tools JSON from the wire cache, and kind 10 — the org.json
// header serialized before `messages` was added. Golden tests pin the bytes.

/// Render the full openai-chat request body:
/// `{"<members in insertion order>,"messages":[…]}`.
pub fn render_body_openai(header: &[u8], messages_records: &[u8]) -> Result<Vec<u8>, RenderError> {
    let mut c = Cursor { b: header, i: 0 };
    let count = c.u32()? as usize;
    let mut out = Vec::with_capacity(header.len() * 2 + messages_records.len() + 64);
    out.push(b'{');
    let mut wrote = false;
    for _ in 0..count {
        let kind = c.u8()?;
        if kind == 10 {
            let n = c.u32()? as usize;
            let raw = c.bytes(n)?;
            if raw.is_empty() {
                continue;
            }
            if wrote {
                out.push(b',');
            }
            out.extend_from_slice(raw);
            wrote = true;
            continue;
        }
        if wrote {
            out.push(b',');
        }
        wrote = true;
        match kind {
            0 => {
                out.extend_from_slice(b"\"model\":\"");
                write_escaped_payload(&mut c, &mut out)?;
                out.push(b'"');
            }
            1 => {
                out.extend_from_slice(b"\"max_tokens\":");
                out.extend_from_slice(c.i64()?.to_string().as_bytes());
            }
            2 => {
                out.extend_from_slice(b"\"max_completion_tokens\":");
                out.extend_from_slice(c.i64()?.to_string().as_bytes());
            }
            3 => {
                out.extend_from_slice(b"\"stream\":");
                out.extend_from_slice(match c.u8()? {
                    0 => b"false",
                    1 => b"true",
                    v => return Err(RenderError::BadHeaderKind(v)),
                });
            }
            4 => {
                // Verbatim number token from the JVM (numberToString): validate
                // the charset so a Kotlin-side bug can never emit garbage.
                let n = c.u32()? as usize;
                let tok = c.bytes(n)?;
                if tok.is_empty()
                    || !tok.iter().all(|b| {
                        b.is_ascii_digit() || matches!(b, b'.' | b'e' | b'E' | b'+' | b'-')
                    })
                {
                    return Err(RenderError::BadNumberToken);
                }
                out.extend_from_slice(b"\"temperature\":");
                out.extend_from_slice(tok);
            }
            5 => {
                out.extend_from_slice(b"\"stream_options\":{\"include_usage\":");
                out.extend_from_slice(match c.u8()? {
                    0 => b"false",
                    1 => b"true",
                    v => return Err(RenderError::BadHeaderKind(v)),
                });
                out.push(b'}');
            }
            6 => {
                let n = c.u32()? as usize;
                out.extend_from_slice(b"\"tools\":");
                out.extend_from_slice(c.bytes(n)?);
            }
            7 => {
                out.extend_from_slice(b"\"tool_choice\":\"");
                write_escaped_payload(&mut c, &mut out)?;
                out.push(b'"');
            }
            8 => {
                let klen = c.u32()? as usize;
                let key = c.take_str(klen)?;
                let vlen = c.u32()? as usize;
                let val = c.bytes(vlen)?;
                out.push(b'"');
                json_escape_into(&mut out, key);
                out.extend_from_slice(b"\":");
                out.extend_from_slice(val);
            }
            9 => {
                let klen = c.u32()? as usize;
                let key = c.take_str(klen)?;
                let vlen = c.u32()? as usize;
                let val = c.take_str(vlen)?;
                out.push(b'"');
                json_escape_into(&mut out, key);
                out.extend_from_slice(b"\":\"");
                json_escape_into(&mut out, val);
                out.push(b'"');
            }
            v => return Err(RenderError::BadHeaderKind(v)),
        }
    }
    if wrote {
        out.push(b',');
    }
    out.extend_from_slice(b"\"messages\":");
    write_messages_array(&mut out, messages_records)?;
    out.push(b'}');
    Ok(out)
}
