//! Minimal strict JSON reader + canonical writer for the context protocol.
//!
//! Request bytes are a UTF-8 JSON document; response bytes are canonical UTF-8
//! JSON with a fixed key order per op (protocol.rs), no whitespace, and
//! minimal escaping:
//!
//!   `"` → `\"`, `\` → `\\`, `\b` `\f` `\n` `\r` `\t` for the short control
//!   chars, other < 0x20 → lowercase `\u00xx`; `/` is NOT escaped and
//!   non-ASCII rides as raw UTF-8.
//!
//! Kotlin's `ContextCodec` writes the exact same bytes for the shadow
//! comparison. Do not use `body::json_escape_into` here: that one mirrors
//! Android org.json's `\/` escaping for wire bodies; this protocol is our own
//! canonical schema and must agree across the two languages, not with org.json.
//!
//! The reader is deliberately strict RFC 8259 (same stance as sse.rs): bad
//! escapes, lone surrogates, leading zeros, trailing junk and trailing commas
//! are refused, which sends the caller back to Kotlin. Duplicate object keys
//! are kept in source order and `get` returns the LAST one, mirroring
//! org.json's `JSONObject.put` overwrite — the semantics Kotlin's
//! `JSONObject(argsJson).optString(...)` path lookup has.

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum Json {
    Null,
    Bool(bool),
    Num(String),
    Str(String),
    Arr(Vec<Json>),
    Obj(Vec<(String, Json)>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum JsonError {
    Syntax,
    Depth,
    BadEscape,
    BadUnicode,
    BadNumber,
    Trailing,
}

impl Json {
    #[cfg(test)]
    pub(crate) fn as_str(&self) -> Option<&str> {
        match self {
            Json::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }

    pub(crate) fn as_i64(&self) -> Option<i64> {
        match self {
            Json::Num(t) => t.parse::<i64>().ok(),
            _ => None,
        }
    }

    #[cfg(test)]
    pub(crate) fn as_bool(&self) -> Option<bool> {
        match self {
            Json::Bool(b) => Some(*b),
            _ => None,
        }
    }

    #[cfg(test)]
    pub(crate) fn as_array(&self) -> Option<&[Json]> {
        match self {
            Json::Arr(a) => Some(a.as_slice()),
            _ => None,
        }
    }

    /// Last occurrence wins (org.json `put` overwrite semantics).
    pub(crate) fn get(&self, key: &str) -> Option<&Json> {
        match self {
            Json::Obj(members) => members
                .iter()
                .rev()
                .find(|(k, _)| k == key)
                .map(|(_, v)| v),
            _ => None,
        }
    }
}

const MAX_DEPTH: usize = 64;

pub(crate) fn parse(input: &str) -> Result<Json, JsonError> {
    let mut p = Parser {
        b: input.as_bytes(),
        i: 0,
        depth: 0,
    };
    let value = p.parse_value()?;
    p.skip_ws();
    if p.i != p.b.len() {
        return Err(JsonError::Trailing);
    }
    Ok(value)
}

/// Canonical string (with quotes) into `out`, matching Kotlin's
/// `ContextCodec.appendJsonString` byte-for-byte.
pub(crate) fn write_string(out: &mut Vec<u8>, s: &str) {
    out.push(b'"');
    for c in s.chars() {
        match c {
            '"' => out.extend_from_slice(b"\\\""),
            '\\' => out.extend_from_slice(b"\\\\"),
            '\u{08}' => out.extend_from_slice(b"\\b"),
            '\u{0C}' => out.extend_from_slice(b"\\f"),
            '\n' => out.extend_from_slice(b"\\n"),
            '\r' => out.extend_from_slice(b"\\r"),
            '\t' => out.extend_from_slice(b"\\t"),
            c if (c as u32) < 0x20 => {
                out.extend_from_slice(format!("\\u{:04x}", c as u32).as_bytes());
            }
            c => {
                let mut buf = [0u8; 4];
                out.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
            }
        }
    }
    out.push(b'"');
}

struct Parser<'a> {
    b: &'a [u8],
    i: usize,
    depth: usize,
}

impl<'a> Parser<'a> {
    fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }

    fn skip_ws(&mut self) {
        while matches!(self.peek(), Some(b' ') | Some(b'\t') | Some(b'\n') | Some(b'\r')) {
            self.i += 1;
        }
    }

    fn enter(&mut self) -> Result<(), JsonError> {
        self.depth += 1;
        if self.depth > MAX_DEPTH {
            return Err(JsonError::Depth);
        }
        Ok(())
    }

    fn parse_value(&mut self) -> Result<Json, JsonError> {
        self.skip_ws();
        let c = self.peek().ok_or(JsonError::Syntax)?;
        match c {
            b'{' => self.parse_object(),
            b'[' => self.parse_array(),
            b'"' => Ok(Json::Str(self.parse_string()?)),
            b't' => {
                self.expect_literal(b"true")?;
                Ok(Json::Bool(true))
            }
            b'f' => {
                self.expect_literal(b"false")?;
                Ok(Json::Bool(false))
            }
            b'n' => {
                self.expect_literal(b"null")?;
                Ok(Json::Null)
            }
            b'-' | b'0'..=b'9' => self.parse_number(),
            _ => Err(JsonError::Syntax),
        }
    }

    fn expect_literal(&mut self, lit: &[u8]) -> Result<(), JsonError> {
        if self.b.len() - self.i < lit.len() || &self.b[self.i..self.i + lit.len()] != lit {
            return Err(JsonError::Syntax);
        }
        self.i += lit.len();
        Ok(())
    }

    fn parse_object(&mut self) -> Result<Json, JsonError> {
        self.enter()?;
        self.i += 1; // '{'
        let mut members = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.i += 1;
            self.depth -= 1;
            return Ok(Json::Obj(members));
        }
        loop {
            self.skip_ws();
            if self.peek() != Some(b'"') {
                return Err(JsonError::Syntax);
            }
            let key = self.parse_string()?;
            self.skip_ws();
            if self.peek() != Some(b':') {
                return Err(JsonError::Syntax);
            }
            self.i += 1;
            let value = self.parse_value()?;
            members.push((key, value));
            self.skip_ws();
            match self.peek() {
                Some(b',') => {
                    self.i += 1;
                }
                Some(b'}') => {
                    self.i += 1;
                    self.depth -= 1;
                    return Ok(Json::Obj(members));
                }
                _ => return Err(JsonError::Syntax),
            }
        }
    }

    fn parse_array(&mut self) -> Result<Json, JsonError> {
        self.enter()?;
        self.i += 1; // '['
        let mut items = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.i += 1;
            self.depth -= 1;
            return Ok(Json::Arr(items));
        }
        loop {
            let value = self.parse_value()?;
            items.push(value);
            self.skip_ws();
            match self.peek() {
                Some(b',') => {
                    self.i += 1;
                }
                Some(b']') => {
                    self.i += 1;
                    self.depth -= 1;
                    return Ok(Json::Arr(items));
                }
                _ => return Err(JsonError::Syntax),
            }
        }
    }

    fn parse_string(&mut self) -> Result<String, JsonError> {
        // caller guarantees the opening quote
        self.i += 1;
        let mut out = String::new();
        loop {
            let start = self.i;
            while self.i < self.b.len() {
                let c = self.b[self.i];
                if c == b'"' || c == b'\\' || c < 0x20 {
                    break;
                }
                self.i += 1;
            }
            if self.i > start {
                // Input is a &str and the scan stops only at ASCII bytes, so
                // the slice is always on char boundaries.
                let chunk = std::str::from_utf8(&self.b[start..self.i]).map_err(|_| JsonError::Syntax)?;
                out.push_str(chunk);
            }
            let c = self.peek().ok_or(JsonError::Syntax)?;
            if c == b'"' {
                self.i += 1;
                return Ok(out);
            }
            if c < 0x20 {
                return Err(JsonError::Syntax);
            }
            // backslash
            self.i += 1;
            let esc = self.peek().ok_or(JsonError::Syntax)?;
            self.i += 1;
            match esc {
                b'"' => out.push('"'),
                b'\\' => out.push('\\'),
                b'/' => out.push('/'),
                b'b' => out.push('\u{08}'),
                b'f' => out.push('\u{0C}'),
                b'n' => out.push('\n'),
                b'r' => out.push('\r'),
                b't' => out.push('\t'),
                b'u' => {
                    let hi = self.parse_hex4()?;
                    let cp = if (0xD800..=0xDBFF).contains(&hi) {
                        if self.peek() != Some(b'\\') || self.b.get(self.i + 1) != Some(&b'u') {
                            return Err(JsonError::BadUnicode);
                        }
                        self.i += 2;
                        let lo = self.parse_hex4()?;
                        if !(0xDC00..=0xDFFF).contains(&lo) {
                            return Err(JsonError::BadUnicode);
                        }
                        0x10000 + (((hi as u32 - 0xD800) << 10) | (lo as u32 - 0xDC00))
                    } else if (0xDC00..=0xDFFF).contains(&hi) {
                        return Err(JsonError::BadUnicode);
                    } else {
                        hi as u32
                    };
                    let ch = char::from_u32(cp).ok_or(JsonError::BadUnicode)?;
                    out.push(ch);
                }
                _ => return Err(JsonError::BadEscape),
            }
        }
    }

    fn parse_hex4(&mut self) -> Result<u16, JsonError> {
        if self.b.len() - self.i < 4 {
            return Err(JsonError::BadUnicode);
        }
        let mut v: u16 = 0;
        for _ in 0..4 {
            let c = self.b[self.i];
            let d = match c {
                b'0'..=b'9' => (c - b'0') as u16,
                b'a'..=b'f' => (c - b'a' + 10) as u16,
                b'A'..=b'F' => (c - b'A' + 10) as u16,
                _ => return Err(JsonError::BadUnicode),
            };
            v = (v << 4) | d;
            self.i += 1;
        }
        Ok(v)
    }

    fn parse_number(&mut self) -> Result<Json, JsonError> {
        let start = self.i;
        if self.peek() == Some(b'-') {
            self.i += 1;
        }
        match self.peek() {
            Some(b'0') => {
                self.i += 1;
            }
            Some(b'1'..=b'9') => {
                self.i += 1;
                while matches!(self.peek(), Some(b'0'..=b'9')) {
                    self.i += 1;
                }
            }
            _ => return Err(JsonError::BadNumber),
        }
        if self.peek() == Some(b'.') {
            self.i += 1;
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(JsonError::BadNumber);
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.i += 1;
            }
        }
        if matches!(self.peek(), Some(b'e') | Some(b'E')) {
            self.i += 1;
            if matches!(self.peek(), Some(b'+') | Some(b'-')) {
                self.i += 1;
            }
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(JsonError::BadNumber);
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.i += 1;
            }
        }
        let token = std::str::from_utf8(&self.b[start..self.i]).map_err(|_| JsonError::BadNumber)?;
        Ok(Json::Num(token.to_string()))
    }
}
