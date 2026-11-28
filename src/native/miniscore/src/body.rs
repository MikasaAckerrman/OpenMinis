//! [W3-A2] R1 phase one: one-pass wire rendering of the OpenAI chat-completions
//! `messages` array from a COMPACT RECORD STREAM.
//!
//! Kotlin builds the record stream with plain byte writes (no JSON tree, no
//! escapes — this module owns ALL JSON escaping), then a single call renders
//! the array. The full-body render (model/tools/params + straight-to-bytes,
//! eliminating body.toString()) is A2b; this slice replaces the per-round
//! JSONObject tree of the history alone — the dominant allocation.
//!
//! Record format (little-endian, length-prefixed):
//!   u32 msg_count
//!   per message:
//!     u8 role: 0=system 1=user 2=assistant 3=tool
//!     u8 part_count
//!     per part:
//!       u8 kind: 0=text 1=tool_use 2=tool_result_text 3=image
//!       u32 len, payload bytes:
//!         text:            raw UTF-8
//!         tool_use:        u8 separate: id_len u32, id, name_len u32, name,
//!                          args_len u32, args_raw (already-escaped JSON text
//!                          from the wire cache — emitted verbatim)
//!         tool_result_text: u8 separate: tool_use_id_len u32, tool_use_id,
//!                          text raw UTF-8
//!         image:            mime_len u32, mime, data_len u32, BASE64 payload
//!                           (Kotlin sends the memoized b64 string verbatim)

#[derive(Debug, PartialEq)]
pub enum RenderError {
    Truncated,
    BadRole(u8),
    BadPartKind(u8),
    /// Header record stream (A2b): unknown param kind or bad boolean value.
    BadHeaderKind(u8),
    /// Header record stream (A2b): the verbatim temperature token contains
    /// characters that cannot appear in a JSON number — refuse, never emit.
    BadNumberToken,
}

/// Escape a UTF-8 string into JSON string CONTENT (no surrounding quotes),
/// single pass, \uXXXX for control chars — byte-for-byte compatible with
/// org.json's escaping for the inputs the app sends (see golden tests).
pub fn json_escape_into(out: &mut Vec<u8>, s: &str) {
    for c in s.chars() {
        match c {
            '"' => out.extend_from_slice(b"\\\""),
            '\\' => out.extend_from_slice(b"\\\\"),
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
    fn u32(&mut self) -> Result<u32, RenderError> {
        if self.i + 4 > self.b.len() {
            return Err(RenderError::Truncated);
        }
        let v = u32::from_le_bytes([self.b[self.i], self.b[self.i + 1], self.b[self.i + 2], self.b[self.i + 3]]);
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
/// JSON array literal, byte-compatible with the org.json tree Kotlin builds
/// (golden tests pin this).
pub fn render_messages_openai(records: &[u8]) -> Result<Vec<u8>, RenderError> {
    let mut out = Vec::with_capacity(records.len() * 2 + 16);
    write_messages_array(&mut out, records)?;
    Ok(out)
}

/// Shared `messages` array writer — the standalone messages render and the
/// full-body render (A2b) emit the same bytes from the same record stream.
fn write_messages_array(mut out: &mut Vec<u8>, records: &[u8]) -> Result<(), RenderError> {
    let mut c = Cursor { b: records, i: 0 };
    let msg_count = c.u32()? as usize;
    out.push(b'[');
    for m in 0..msg_count {
        if m > 0 {
            out.push(b',');
        }
        let role = c.u8()?;
        let role_s = match role {
            0 => "system",
            1 => "user",
            2 => "assistant",
            3 => "tool",
            _ => return Err(RenderError::BadRole(role)),
        };
        let part_count = c.u8()? as usize;
        out.extend_from_slice(b"{\"role\":\"");
        out.extend_from_slice(role_s.as_bytes());
        out.extend_from_slice(b"\"");
        if part_count == 0 {
            out.extend_from_slice(b",\"content\":\"\"}");
            continue;
        }
        // any parts → content is an array of typed parts (openai multimodal)
        out.extend_from_slice(b",\"content\":[");
        for p in 0..part_count {
            if p > 0 {
                out.push(b',');
            }
            let kind = c.u8()?;
            let len = c.u32()? as usize;
            match kind {
                0 => {
                    let text = c.take_str(len)?;
                    out.extend_from_slice(b"{\"type\":\"text\",\"text\":\"");
                    json_escape_into(&mut out, text);
                    out.push(b'"');
                    out.push(b'}');
                }
                1 => {
                    // tool_use
                    let id_len = c.u32()? as usize;
                    let id = c.take_str(id_len)?;
                    let name_len = c.u32()? as usize;
                    let name = c.take_str(name_len)?;
                    let args_len = c.u32()? as usize;
                    let args = c.take_str(args_len)?;
                    out.extend_from_slice(b"{\"type\":\"function\",\"id\":\"");
                    json_escape_into(&mut out, id);
                    out.extend_from_slice(b"\",\"function\":{\"name\":\"");
                    json_escape_into(&mut out, name);
                    out.extend_from_slice(b"\",\"arguments\":");
                    // args is ALREADY-ESCAPED JSON text from the wire cache:
                    // emit verbatim, no re-escaping (single source of truth).
                    out.extend_from_slice(args.as_bytes());
                    out.extend_from_slice(b"}}");
                }
                2 => {
                    // tool result: content text + optional base64 image tail
                    let tid_len = c.u32()? as usize;
                    let tid = c.take_str(tid_len)?;
                    let text_len = c.u32()? as usize;
                    let text = c.take_str(text_len)?;
                    out.extend_from_slice(b"{\"type\":\"tool_result\",\"tool_use_id\":\"");
                    json_escape_into(&mut out, tid);
                    out.extend_from_slice(b"\",\"content\":[{\"type\":\"text\",\"text\":\"");
                    json_escape_into(&mut out, text);
                    out.extend_from_slice(b"\"}");
                    // optional attached image inside the SAME record payload:
                    // u8 flag 0/1, then mime_len u32, mime, b64_len u32, b64
                    let has_img = c.u8()?;
                    if has_img == 1 {
                        let mime_len = c.u32()? as usize;
                        let mime = c.take_str(mime_len)?;
                        let b64_len = c.u32()? as usize;
                        let b64 = c.take_str(b64_len)?;
                        out.extend_from_slice(b",{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:");
                        json_escape_into(&mut out, mime);
                        out.extend_from_slice(b";base64,");
                        out.extend_from_slice(b64.as_bytes());
                        out.extend_from_slice(b"\"}}");
                    }
                    out.push(b']');
                    out.push(b'}');
                }
                3 => {
                    // bare image part (user attachments)
                    let mime_len = c.u32()? as usize;
                    let mime = c.take_str(mime_len)?;
                    let b64_len = c.u32()? as usize;
                    let b64 = c.take_str(b64_len)?;
                    out.extend_from_slice(b"{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:");
                    json_escape_into(&mut out, mime);
                    out.extend_from_slice(b";base64,");
                    out.extend_from_slice(b64.as_bytes());
                    out.extend_from_slice(b"\"}}");
                }
                k => return Err(RenderError::BadPartKind(k)),
            }
        }
        out.extend_from_slice(b"]}");
    }
    out.push(b']');
    Ok(())
}

// ---------------------------------------------------------------------------
// [W3-A2b] Full-body render: header params + tools + messages in ONE pass —
// the remaining JSONObject tree in buildRequestBody (body.toString()) goes
// away entirely.
//
// Kotlin emits the header as a record stream too, with params IN INSERTION
// ORDER (org.json JSONObject preserves insertion order, so feeding records in
// body.put order keeps the bytes identical — golden pins this). Values the
// JVM already owns byte-exactly ride VERBATIM: temperature comes from
// JSONObject.numberToString (Java owns float formatting; Rust never formats a
// float), tools JSON from the wire cache (serialized once per distinct list).
//
// Header record stream (little-endian):
//   u32 param_count
//   per param:
//     u8 kind:
//       0 model         u32 len, utf8   → "model":"…"
//       1 max_tokens    i64 LE          → "max_tokens":N
//       2 max_completion_tokens i64 LE  → "max_completion_tokens":N
//       3 stream        u8 0/1          → "stream":true|false
//       4 temperature   u32 len, VERBATIM number token (numberToString)
//       5 stream_options_include_usage u8 → "stream_options":{"include_usage":…}
//       6 tools         u32 len, VERBATIM pre-serialized JSON
//       7 tool_choice   u32 len, utf8   → "tool_choice":"…"
//       8 custom_json   u32 klen, key, u32 vlen, VERBATIM value
//                       (provider thinking/reasoning param objects)
//       9 custom_str    u32 klen, key, u32 vlen, utf8 (escaped here)
//                       → "<key>":"<escaped>"
//   then: u32 msg_count… — the SAME record stream render_messages_openai eats.

/// Render the full openai-chat request body: `{"<params in insertion order>,
/// "messages":[…]}` — byte-compatible with the org.json body Kotlin builds
/// today (golden pins), without any JSONObject tree.
pub fn render_body_openai(header: &[u8], messages_records: &[u8]) -> Result<Vec<u8>, RenderError> {
    let mut c = Cursor { b: header, i: 0 };
    let count = c.u32()? as usize;
    let mut out = Vec::with_capacity(header.len() * 2 + messages_records.len() + 64);
    out.push(b'{');
    for p in 0..count {
        if p > 0 {
            out.push(b',');
        }
        match c.u8()? {
            0 => {
                out.extend_from_slice(b"\"model\":\"");
                write_escaped_str(&mut c, &mut out)?;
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
                    || !tok.iter().all(|b| b.is_ascii_digit() || matches!(b, b'.' | b'e' | b'E' | b'+' | b'-'))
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
                write_escaped_str(&mut c, &mut out)?;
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
    if count > 0 {
        out.push(b',');
    }
    out.extend_from_slice(b"\"messages\":");
    write_messages_array(&mut out, messages_records)?;
    out.push(b'}');
    Ok(out)
}

/// Read a length-prefixed UTF-8 string and escape it into the output.
fn write_escaped_str(c: &mut Cursor<'_>, out: &mut Vec<u8>) -> Result<(), RenderError> {
    let n = c.u32()? as usize;
    let s = c.take_str(n)?;
    json_escape_into(out, s);
    Ok(())
}
