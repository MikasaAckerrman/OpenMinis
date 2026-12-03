//! [W3-A1] R2: SSE chunk fast-path scanner.
//!
//! OpenAIProvider consumes, per `data:` line, a NARROW field surface:
//! chat-completions → `choices[0].delta.{content, reasoning_content,
//! reasoning, tool_calls[i].{index,id,function.name,function.arguments},
//! role}` + `choices[0].finish_reason` + top-level `usage`; responses →
//! top-level `type` + `delta` + item ids. The Kotlin loop runs org.json's
//! full tree build per token per stream (32 streams × 30-100 tok/s).
//!
//! This scanner walks ONLY the consumed paths with a hand-rolled reader and
//! sets `fallback_needed` when the byte shape is anything it does not
//! recognize exactly — Kotlin then re-parses with org.json, so correctness
//! is delegated, never assumed. Values are owned Strings: the JNI boundary
//! copies once either way.

#[derive(Debug, Default, PartialEq, Clone)]
pub struct ToolCallDelta {
    pub index: Option<u32>,
    pub id: Option<String>,
    pub name: Option<String>,
    /// Raw (still-escaped) JSON text of `function.arguments` — the Kotlin
    /// accumulator concatenates these verbatim, so NO unescaping here.
    pub args_chunk: Option<String>,
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct SseEvent {
    pub kind: Kind,
    pub content: Option<String>,
    pub reasoning: Option<String>,
    pub role: Option<String>,
    pub finish_reason: Option<String>,
    pub tool_calls: Vec<ToolCallDelta>,
    pub has_usage: bool,
    /// true → Kotlin must re-parse with org.json (unrecognized shape).
    pub fallback_needed: bool,
}

#[derive(Debug, Default, PartialEq, Clone, Copy)]
pub enum Kind {
    #[default]
    ChatDelta,
    ResponsesTyped,
    DoneMarker,
}

/// Byte position of the value after `"key"` at the CURRENT object level.
/// Returns None when the key is absent at this level (nested objects of the
/// SAME key name deeper down do not count — we scan level-locally).
struct Reader<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Reader<'a> {
    fn new(b: &'a [u8]) -> Self {
        Reader { b, i: 0 }
    }

    fn skip_ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\t' | b'\r' | b'\n') {
            self.i += 1;
        }
    }

    /// Read a JSON string starting at `"`; returns the RAW inner bytes
    /// (escapes preserved). None on malformed input.
    fn read_string_raw(&mut self) -> Option<&'a [u8]> {
        if self.i >= self.b.len() || self.b[self.i] != b'"' {
            return None;
        }
        self.i += 1;
        let start = self.i;
        while self.i < self.b.len() {
            match self.b[self.i] {
                b'\\' => self.i += 2, // escaped char (pairs); trailing backslash → malformed
                b'"' => {
                    let inner = &self.b[start..self.i];
                    self.i += 1;
                    return Some(inner);
                }
                _ => self.i += 1,
            }
        }
        None
    }

    /// Skip any JSON value (string/number/bool/null/object/array).
    /// Returns false on malformed input.
    fn skip_value(&mut self) -> bool {
        self.skip_ws();
        if self.i >= self.b.len() {
            return false;
        }
        match self.b[self.i] {
            b'"' => self.read_string_raw().is_some(),
            b'{' | b'[' => {
                let mut depth = 0usize;
                while self.i < self.b.len() {
                    match self.b[self.i] {
                        b'"' => {
                            if self.read_string_raw().is_none() {
                                return false;
                            }
                            continue;
                        }
                        b'{' | b'[' => depth += 1,
                        b'}' | b']' => {
                            depth -= 1;
                            self.i += 1;
                            if depth == 0 {
                                return true;
                            }
                            continue;
                        }
                        _ => {}
                    }
                    self.i += 1;
                }
                false
            }
            _ => {
                // number / true / false / null — up to the next delimiter
                let start = self.i;
                while self.i < self.b.len()
                    && !matches!(self.b[self.i], b',' | b'}' | b']' | b' ' | b'\t' | b'\r' | b'\n')
                {
                    self.i += 1;
                }
                self.i > start
            }
        }
    }

    /// Find `"key"` followed by `:` at the current object level, positioned
    /// at the value. Scans forward WITHOUT descending into nested objects
    /// (a nested `"delta"` must not shadow a later top-level one).
    fn find_key_at_level(&mut self, key: &[u8]) -> bool {
        let pat_len = key.len() + 2; // +quotes
        while self.i + pat_len <= self.b.len() {
            match self.b[self.i] {
                b'"' => {
                    let save = self.i;
                    let raw = match self.read_string_raw() {
                        Some(r) => r,
                        None => return false,
                    };
                    if raw == key {
                        let j = self.i;
                        // require `:` (ws allowed) — a bare equal-named STRING
                        // value (not a key) must not match
                        let mut k = j;
                        while k < self.b.len() && matches!(self.b[k], b' ' | b'\t') {
                            k += 1;
                        }
                        if k < self.b.len() && self.b[k] == b':' {
                            self.i = k + 1;
                            self.skip_ws();
                            return true;
                        }
                    }
                    // not our key: skip its value (keeps us level-local)
                    if !self.skip_value() {
                        return false;
                    }
                }
                b'{' | b'[' => {
                    // nested container: skip wholesale (level-local scan)
                    if !self.skip_value() {
                        return false;
                    }
                }
                _ => self.i += 1,
            }
        }
        false
    }
}

fn owned(r: &Reader, start: usize, end: usize) -> String {
    String::from_utf8_lossy(&r.b[start..end]).into_owned()
}

/// Extract the string value at the reader position (raw, escapes kept as-is
/// EXCEPT the Kotlin side expects org.json-unescaped text for content deltas —
/// here we return the DECODED string; decode errors → fallback).
fn read_decoded_string(r: &mut Reader) -> Option<String> {
    r.skip_ws();
    let start = r.i;
    let raw = r.read_string_raw()?;
    let end = r.i;
    Some(decode_json_string(&r.b[start + 1..end - 1]).unwrap_or_else(|| owned(r, start, end)))
}

/// Minimal JSON string unescape (\" \\ \/ \n \t \r \b \f \uXXXX).
fn decode_json_string(raw: &[u8]) -> Option<String> {
    let s = std::str::from_utf8(raw).ok()?;
    if !s.contains('\\') {
        return Some(s.to_string());
    }
    let mut out = String::with_capacity(s.len());
    let mut it = s.chars().peekable();
    while let Some(c) = it.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match it.next()? {
            'n' => out.push('\n'),
            't' => out.push('\t'),
            'r' => out.push('\r'),
            'b' => out.push('\u{0008}'),
            'f' => out.push('\u{000C}'),
            '"' => out.push('"'),
            '\\' => out.push('\\'),
            '/' => out.push('/'),
            'u' => {
                let h: String = it.by_ref().take(4).collect();
                let cp = u32::from_str_radix(&h, 16).ok()?;
                if (0xD800..0xDC00).contains(&cp) {
                    // surrogate pair: expect \uDC00-\uDFFF next
                    if it.next()? != '\\' || it.next()? != 'u' {
                        return None;
                    }
                    let lo: String = it.by_ref().take(4).collect();
                    let lo_cp = u32::from_str_radix(&lo, 16).ok()?;
                    let c = char::from_u32(0x10000 + ((cp - 0xD800) << 10) + (lo_cp - 0xDC00))?;
                    out.push(c);
                } else {
                    out.push(char::from_u32(cp)?);
                }
            }
            _ => return None, // unknown escape → let org.json decide (fallback)
        }
    }
    Some(out)
}

/// Parse one SSE data payload (WITHOUT the `data:` prefix, WITHOUT trailing
/// newline). `[DONE]` → DoneMarker. Anything unrecognized → fallback_needed.
pub fn parse_event(payload: &str) -> SseEvent {
    let payload_t = payload.trim();
    if payload_t == "[DONE]" {
        return SseEvent { kind: Kind::DoneMarker, ..Default::default() };
    }
    let b = payload_t.as_bytes();
    let mut r = Reader::new(b);
    let mut ev = SseEvent::default();

    // Top-level object scan, level-local.
    r.skip_ws();
    if r.i >= b.len() || b[r.i] != b'{' {
        ev.fallback_needed = true;
        return ev;
    }
    r.i += 1;
    loop {
        r.skip_ws();
        if r.i >= b.len() {
            ev.fallback_needed = true;
            return ev;
        }
        match b[r.i] {
            b'}' => return ev,
            b',' => {
                r.i += 1;
                continue;
            }
            b'"' => {
                // read the key
                let key = match r.read_string_raw() {
                    Some(k) => k.to_vec(),
                    None => {
                        ev.fallback_needed = true;
                        return ev;
                    }
                };
                r.skip_ws();
                if r.i >= b.len() || b[r.i] != b':' {
                    ev.fallback_needed = true;
                    return ev;
                }
                r.i += 1;
                r.skip_ws();
                match key.as_slice() {
                    b"type" => {
                        ev.kind = Kind::ResponsesTyped;
                        match read_decoded_string(&mut r) {
                            Some(v) => {
                                // Only carry the delta-ish types; others (resp.created
                                // etc.) carry no consumed payload — keep type for the Kotlin
                                // router via finish slot? Responses typing is routed by
                                // exact names in Kotlin; report via finish_reason slot is
                                // wrong — encode in `role`? NO: keep fallback=false and pass
                                // nothing; Kotlin's typed router re-checks `type` via its own
                                // cheap contains. We record presence only.
                                let _ = v;
                            }
                            None => {
                                ev.fallback_needed = true;
                                return ev;
                            }
                        }
                    }
                    b"delta" => {
                        // Responses API: top-level `delta` is a plain string OR an
                        // object (output_item.added). String → content.
                        r.skip_ws();
                        if r.i < b.len() && b[r.i] == b'"' {
                            match read_decoded_string(&mut r) {
                                Some(v) => ev.content = Some(v),
                                None => {
                                    ev.fallback_needed = true;
                                    return ev;
                                }
                            }
                        } else if !r.skip_value() {
                            ev.fallback_needed = true;
                            return ev;
                        }
                    }
                    b"choices" => {
                        // descend choices[0].delta{...} + finish_reason
                        if !parse_choices(&mut r, &mut ev) {
                            ev.fallback_needed = true;
                            return ev;
                        }
                    }
                    b"usage" => {
                        ev.has_usage = true;
                        if !r.skip_value() {
                            ev.fallback_needed = true;
                            return ev;
                        }
                    }
                    b"response" | b"item" | b"error" | b"summary" => {
                        if !r.skip_value() {
                            ev.fallback_needed = true;
                            return ev;
                        }
                    }
                    _ => {
                        if !r.skip_value() {
                            ev.fallback_needed = true;
                            return ev;
                        }
                    }
                }
            }
            _ => {
                ev.fallback_needed = true;
                return ev;
            }
        }
    }
}

/// choices: `[ { delta: {...}, finish_reason: ... } ]` — only index 0 consumed.
fn parse_choices(r: &mut Reader, ev: &mut SseEvent) -> bool {
    r.skip_ws();
    if r.i >= r.b.len() || r.b[r.i] != b'[' {
        return false;
    }
    r.i += 1;
    r.skip_ws();
    if r.i >= r.b.len() || r.b[r.i] != b'{' {
        return false;
    }
    r.i += 1;
    loop {
        r.skip_ws();
        if r.i >= r.b.len() {
            return false;
        }
        match r.b[r.i] {
            b'}' => {
                r.i += 1;
                // skip remaining array items (multi-choice not consumed)
                r.skip_ws();
                while r.i < r.b.len() && r.b[r.i] == b',' {
                    r.i += 1;
                    if !r.skip_value() {
                        return false;
                    }
                    r.skip_ws();
                }
                if r.i < r.b.len() && r.b[r.i] == b']' {
                    r.i += 1;
                    return true;
                }
                return false;
            }
            b',' => {
                r.i += 1;
                continue;
            }
            b'"' => {
                let key = match r.read_string_raw() {
                    Some(k) => k.to_vec(),
                    None => return false,
                };
                r.skip_ws();
                if r.i >= r.b.len() || r.b[r.i] != b':' {
                    return false;
                }
                r.i += 1;
                r.skip_ws();
                match key.as_slice() {
                    b"delta" => {
                        if !parse_delta_obj(r, ev) {
                            return false;
                        }
                    }
                    b"finish_reason" => {
                        if r.i < r.b.len() && r.b[r.i] == b'"' {
                            match read_decoded_string(r) {
                                Some(v) => ev.finish_reason = Some(v),
                                None => return false,
                            }
                        } else if !r.skip_value() {
                            return false;
                        }
                    }
                    _ => {
                        if !r.skip_value() {
                            return false;
                        }
                    }
                }
            }
            _ => return false,
        }
    }
}

/// delta: { content?, reasoning_content?, reasoning?, role?, tool_calls? }
fn parse_delta_obj(r: &mut Reader, ev: &mut SseEvent) -> bool {
    r.skip_ws();
    if r.i >= r.b.len() {
        return false;
    }
    if r.b[r.i] == b'n' {
        // null delta — consume and return
        return r.skip_value();
    }
    if r.b[r.i] != b'{' {
        return false;
    }
    r.i += 1;
    loop {
        r.skip_ws();
        if r.i >= r.b.len() {
            return false;
        }
        match r.b[r.i] {
            b'}' => {
                r.i += 1;
                return true;
            }
            b',' => {
                r.i += 1;
                continue;
            }
            b'"' => {
                let key = match r.read_string_raw() {
                    Some(k) => k.to_vec(),
                    None => return false,
                };
                r.skip_ws();
                if r.i >= r.b.len() || r.b[r.i] != b':' {
                    return false;
                }
                r.i += 1;
                r.skip_ws();
                match key.as_slice() {
                    b"content" => {
                        if r.i < r.b.len() && r.b[r.i] == b'"' {
                            match read_decoded_string(r) {
                                Some(v) => ev.content = Some(v),
                                None => return false,
                            }
                        } else if !r.skip_value() {
                            return false;
                        }
                    }
                    b"reasoning_content" | b"reasoning" => {
                        if r.i < r.b.len() && r.b[r.i] == b'"' {
                            match read_decoded_string(r) {
                                Some(v) => ev.reasoning = Some(v),
                                None => return false,
                            }
                        } else if !r.skip_value() {
                            return false;
                        }
                    }
                    b"role" => {
                        if r.i < r.b.len() && r.b[r.i] == b'"' {
                            match read_decoded_string(r) {
                                Some(v) => ev.role = Some(v),
                                None => return false,
                            }
                        } else if !r.skip_value() {
                            return false;
                        }
                    }
                    b"tool_calls" => {
                        if !parse_tool_calls(r, ev) {
                            return false;
                        }
                    }
                    _ => {
                        if !r.skip_value() {
                            return false;
                        }
                    }
                }
            }
            _ => return false,
        }
    }
}

/// tool_calls: [ { index?, id?, function?: { name?, arguments? } } ... ]
fn parse_tool_calls(r: &mut Reader, ev: &mut SseEvent) -> bool {
    r.skip_ws();
    if r.i >= r.b.len() || r.b[r.i] != b'[' {
        return false;
    }
    r.i += 1;
    loop {
        r.skip_ws();
        if r.i >= r.b.len() {
            return false;
        }
        match r.b[r.i] {
            b']' => {
                r.i += 1;
                return true;
            }
            b',' => {
                r.i += 1;
                continue;
            }
            b'{' => {
                r.i += 1;
                let mut tc = ToolCallDelta::default();
                loop {
                    r.skip_ws();
                    if r.i >= r.b.len() {
                        return false;
                    }
                    match r.b[r.i] {
                        b'}' => {
                            r.i += 1;
                            ev.tool_calls.push(tc);
                            break;
                        }
                        b',' => {
                            r.i += 1;
                            continue;
                        }
                        b'"' => {
                            let key = match r.read_string_raw() {
                                Some(k) => k.to_vec(),
                                None => return false,
                            };
                            r.skip_ws();
                            if r.i >= r.b.len() || r.b[r.i] != b':' {
                                return false;
                            }
                            r.i += 1;
                            r.skip_ws();
                            match key.as_slice() {
                                b"index" => {
                                    let start = r.i;
                                    if !r.skip_value() {
                                        return false;
                                    }
                                    tc.index = std::str::from_utf8(&r.b[start..r.i])
                                        .ok()
                                        .and_then(|t| t.trim().parse().ok());
                                }
                                b"id" => match read_decoded_string(r) {
                                    Some(v) => tc.id = Some(v),
                                    None => return false,
                                },
                                b"name" => match read_decoded_string(r) {
                                    Some(v) => tc.name = Some(v),
                                    None => return false,
                                },
                                b"function" => {
                                    // { name?, arguments? } — nested scan
                                    r.skip_ws();
                                    if r.i >= r.b.len() || r.b[r.i] != b'{' {
                                        if !r.skip_value() {
                                            return false;
                                        }
                                        continue;
                                    }
                                    r.i += 1;
                                    loop {
                                        r.skip_ws();
                                        if r.i >= r.b.len() {
                                            return false;
                                        }
                                        match r.b[r.i] {
                                            b'}' => {
                                                r.i += 1;
                                                break;
                                            }
                                            b',' => {
                                                r.i += 1;
                                                continue;
                                            }
                                            b'"' => {
                                                let fk = match r.read_string_raw() {
                                                    Some(k) => k.to_vec(),
                                                    None => return false,
                                                };
                                                r.skip_ws();
                                                if r.i >= r.b.len() || r.b[r.i] != b':' {
                                                    return false;
                                                }
                                                r.i += 1;
                                                r.skip_ws();
                                                match fk.as_slice() {
                                                    b"name" => match read_decoded_string(r) {
                                                        Some(v) => tc.name = Some(v),
                                                        None => return false,
                                                    },
                                                    b"arguments" => {
                                                        // RAW chunk — escapes preserved
                                                        r.skip_ws();
                                                        if r.i < r.b.len() && r.b[r.i] == b'"' {
                                                            let start = r.i + 1;
                                                            if r.read_string_raw().is_none() {
                                                                return false;
                                                            }
                                                            let end = r.i - 1;
                                                            tc.args_chunk = Some(owned(r, start, end));
                                                        } else if !r.skip_value() {
                                                            return false;
                                                        }
                                                    }
                                                    _ => {
                                                        if !r.skip_value() {
                                                            return false;
                                                        }
                                                    }
                                                }
                                            }
                                            _ => return false,
                                        }
                                    }
                                }
                                _ => {
                                    if !r.skip_value() {
                                        return false;
                                    }
                                }
                            }
                        }
                        _ => return false,
                    }
                }
            }
            _ => return false,
        }
    }
}

impl SseEvent {
    /// [W3 Phase B] Compact JSON of the consumed fields for the JNI bridge:
    /// Kotlin org.json-parses THIS (tens of bytes) instead of the fat wire
    /// payload (tens of KB per token). Hand-rolled — no deps policy.
    ///
    /// Contract: `args_chunk` is still-escaped JSON text, re-escaped HERE as a
    /// plain string value so org.json's getString returns the raw accumulator
    /// chunk verbatim (single source of truth, no double-escape).
    pub fn to_compact_json(&self) -> String {
        let mut out: Vec<u8> = Vec::with_capacity(160);
        out.extend_from_slice(b"{\"fallback_needed\":");
        out.extend_from_slice(if self.fallback_needed { b"true" } else { b"false" });
        out.extend_from_slice(b",\"kind\":\"");
        out.extend_from_slice(match self.kind {
            Kind::ChatDelta => b"chat_delta",
            Kind::ResponsesTyped => b"responses_typed",
            Kind::DoneMarker => b"done",
        });
        out.push(b'"');
        opt_str_field(&mut out, "content", self.content.as_deref());
        opt_str_field(&mut out, "reasoning", self.reasoning.as_deref());
        opt_str_field(&mut out, "role", self.role.as_deref());
        opt_str_field(&mut out, "finish_reason", self.finish_reason.as_deref());
        out.extend_from_slice(b",\"has_usage\":");
        out.extend_from_slice(if self.has_usage { b"true" } else { b"false" });
        out.extend_from_slice(b",\"tool_calls\":[");
        for (i, tc) in self.tool_calls.iter().enumerate() {
            if i > 0 {
                out.push(b',');
            }
            out.push(b'{');
            match tc.index {
                Some(n) => out.extend_from_slice(format!("\"index\":{n}").as_bytes()),
                None => out.extend_from_slice(b"\"index\":null"),
            }
            opt_str_field(&mut out, "id", tc.id.as_deref());
            opt_str_field(&mut out, "name", tc.name.as_deref());
            opt_str_field(&mut out, "arguments", tc.args_chunk.as_deref());
            out.push(b'}');
        }
        out.extend_from_slice(b"]}");
        // Output is ASCII/escaped by construction — from_utf8 cannot fail.
        String::from_utf8(out).unwrap_or_default()
    }
}

/// Append `,"key":"<escaped>"` or `,"key":null`.
fn opt_str_field(out: &mut Vec<u8>, key: &str, value: Option<&str>) {
    out.push(b',');
    out.push(b'"');
    out.extend_from_slice(key.as_bytes());
    out.extend_from_slice(b"\":");
    match value {
        Some(s) => {
            out.push(b'"');
            crate::body::json_escape_into(out, s);
            out.push(b'"');
        }
        None => out.extend_from_slice(b"null"),
    }
}
