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
    let mut c = Cursor { b: records, i: 0 };
    let msg_count = c.u32()? as usize;
    let mut out = Vec::with_capacity(records.len() * 2 + 16);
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
    Ok(out)
}
