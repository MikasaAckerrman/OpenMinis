//! [W3-A1] R2: SSE chunk fast-path scanner.
//!
//! OpenAIProvider's chat-completions loop reads, per `data:` line, a NARROW
//! slice of the event:
//!
//!   choices[0].delta.{content, reasoning_content, reasoning,
//!                     tool_calls[i].{index, id, function.{name, arguments}}}
//!   choices[0].finish_reason
//!   usage                    (re-parsed by org.json on the Kotlin side)
//!   error                    (non-null → the loop throws an LLMError)
//!
//! The loop builds org.json's full tree per token per stream (32 streams ×
//! 30-100 tok/s). This scanner walks only the consumed paths and mirrors
//! them into a binary tree-record ([SseEvent::to_record]); Kotlin rebuilds
//! the same org.json tree from it without parsing a single character, and
//! the loop is handed that — it cannot tell the two events apart.
//!
//! Mirror contract — the invariant the device shadow mode checks per event:
//!
//!   accepts  ⇒ the payload is STRICT JSON in the consumed shape, and every
//!              consumed key is carried as absent / null / value exactly as
//!              the wire has it. Nothing else is kept.
//!   rejects  ⇒ fallback_needed: Kotlin re-parses with org.json.
//!
//! The strictness is load-bearing. org.json refuses some inputs a lenient
//! skip would wave through (bad escapes, `1e999`, trailing junk) and the
//! legacy path then DROPS the whole event; the fast path must never show
//! the loop an event org.json never would. And everything org.json is more
//! lenient about — comments, single quotes, trailing commas, unpaired
//! `\uXXXX` — is refused here too, so those land on the org.json path as
//! well. Correctness is delegated, never assumed.
//!
//! Duplicate keys are refused wherever they sit. What org.json makes of
//! them depends on its build — the Harmony-derived one keeps the last
//! value, the upstream one throws — and the legacy path would then drop
//! the event. Delegating is right under both.
//!
//! Not mirrored: `delta.role`. Only the debug-gated T321 block reads it.

/// A consumed JSON key exactly as the wire carries it.
#[derive(Debug, Default, PartialEq, Clone)]
pub enum Field<T = String> {
    /// Key absent on the wire.
    #[default]
    Absent,
    /// Key present with JSON `null`. Mirrored rather than collapsed into
    /// Absent: the loop reads presence (`delta.has("reasoning_content")`).
    Null,
    /// Key present with a value of the expected type (strings decoded).
    Value(T),
}

impl<T> Field<T> {
    pub fn is_absent(&self) -> bool {
        matches!(self, Field::Absent)
    }
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct Function {
    pub name: Field,
    /// Decoded like every other string: the loop concatenates what
    /// org.json's `optString` returns — already-unescaped argument chunks.
    pub arguments: Field,
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct ToolCall {
    pub index: Field<i32>,
    pub id: Field,
    pub function: Field<Function>,
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct Delta {
    pub content: Field,
    /// The two reasoning keys stay SEPARATE — the loop reads
    /// `reasoning_content` with priority (`rc.ifEmpty { reasoning }`) and
    /// tracks key presence of each.
    pub reasoning_content: Field,
    pub reasoning: Field,
    pub tool_calls: Field<Vec<ToolCall>>,
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct Choice {
    pub delta: Field<Delta>,
    pub finish_reason: Field,
}

#[derive(Debug, Default, PartialEq, Clone)]
pub struct SseEvent {
    pub kind: Kind,
    /// Only element 0 is mirrored — the loop reads `choices[0]` alone.
    pub choices: Field<Vec<Choice>>,
    /// Verbatim wire text of the top-level `usage` object: the loop hands
    /// it to org.json (`usage.toString()`, parseChatCompletionsUsage) and
    /// nothing here pretends to know its schema.
    pub usage: Field,
    /// true → Kotlin must re-parse with org.json (not mirrorable).
    pub fallback_needed: bool,
}

#[derive(Debug, Default, PartialEq, Clone, Copy)]
pub enum Kind {
    #[default]
    ChatDelta,
    /// Any top-level `type` — Responses API events are out of scope here.
    ResponsesTyped,
    DoneMarker,
}

/// Binary tree-record layout — mirrored 1:1 by `SseNative.kt`.
///
/// ```text
/// u8        FORMAT
/// value  := tag:u8 …
///   0x00 null
///   0x01 string   i32 len + UTF-8 bytes
///   0x02 int      i32
///   0x03 raw      i32 len + UTF-8 bytes of one JSON value (org.json re-parses it)
///   0x04 object   i32 count + count × (key:u8, value)
///   0x05 array    i32 count + count × value
/// ```
///
/// Integers are little-endian. The key table is fixed and shared with the
/// Kotlin decoder; the .so and that decoder ship in the same APK, so the
/// format never meets an older peer.
pub mod record {
    pub const FORMAT: u8 = 0x01;
    pub const NULL: u8 = 0x00;
    pub const STRING: u8 = 0x01;
    pub const INT: u8 = 0x02;
    pub const RAW: u8 = 0x03;
    pub const OBJECT: u8 = 0x04;
    pub const ARRAY: u8 = 0x05;

    pub const CHOICES: u8 = 1;
    pub const DELTA: u8 = 2;
    pub const CONTENT: u8 = 3;
    pub const REASONING_CONTENT: u8 = 4;
    pub const REASONING: u8 = 5;
    pub const TOOL_CALLS: u8 = 6;
    pub const FINISH_REASON: u8 = 7;
    pub const USAGE: u8 = 8;
    pub const INDEX: u8 = 9;
    pub const ID: u8 = 10;
    pub const FUNCTION: u8 = 11;
    pub const NAME: u8 = 12;
    pub const ARGUMENTS: u8 = 13;
}

/// Skipped containers may nest this deep before the scanner gives up and
/// delegates (recursion here must not become a stack overflow in-process).
const MAX_SKIP_DEPTH: usize = 64;

/// Keys of all objects open on one path, before the scanner gives up and
/// delegates. A real chunk path holds ~20 (top level → choice → delta).
const MAX_PATH_KEYS: usize = 64;

/// `Err(())` everywhere below = "not mirrorable, org.json decides".
type Scan = Result<(), ()>;

struct Reader<'a> {
    b: &'a [u8],
    i: usize,
    skip_depth: usize,
    /// Keys of every object currently open, oldest first, each packed as
    /// `start << 32 | len`. An object's own keys are `keys[mark..key_top]`
    /// where `mark` is the `key_top` its iteration began at.
    keys: [u64; MAX_PATH_KEYS],
    key_top: usize,
}

impl<'a> Reader<'a> {
    fn new(b: &'a [u8]) -> Self {
        Reader {
            b,
            i: 0,
            skip_depth: 0,
            keys: [0; MAX_PATH_KEYS],
            key_top: 0,
        }
    }

    /// Record a key of the object whose keys begin at `mark`. Err when that
    /// object already has one by this name, or the path is too wide.
    fn remember_key(&mut self, mark: usize, start: usize, key: &[u8]) -> Scan {
        if self.key_top == self.keys.len() {
            return Err(());
        }
        let b = self.b;
        let duplicate = self.keys[mark..self.key_top].iter().any(|packed| {
            let s = (packed >> 32) as usize;
            &b[s..s + (packed & 0xffff_ffff) as usize] == key
        });
        if duplicate {
            return Err(());
        }
        self.keys[self.key_top] = ((start as u64) << 32) | key.len() as u64;
        self.key_top += 1;
        Ok(())
    }

    fn skip_ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\t' | b'\r' | b'\n') {
            self.i += 1;
        }
    }

    fn peek(&mut self) -> Option<u8> {
        self.skip_ws();
        self.b.get(self.i).copied()
    }

    fn eat(&mut self, c: u8) -> bool {
        self.peek() == Some(c) && {
            self.i += 1;
            true
        }
    }

    fn eat_literal(&mut self, lit: &[u8]) -> Scan {
        if self.b[self.i..].starts_with(lit) {
            self.i += lit.len();
            Ok(())
        } else {
            Err(())
        }
    }

    fn eat_null(&mut self) -> bool {
        self.eat_literal(b"null").is_ok()
    }

    /// Read a STRICT JSON string starting at `"`; returns the inner bytes
    /// with escapes still written (the caller decides whether to decode).
    /// None on any byte sequence that is not JSON.
    fn read_string_raw(&mut self) -> Option<&'a [u8]> {
        if self.b.get(self.i) != Some(&b'"') {
            return None;
        }
        let start = self.i + 1;
        let mut i = start;
        while i < self.b.len() {
            match self.b[i] {
                b'"' => {
                    self.i = i + 1;
                    return Some(&self.b[start..i]);
                }
                b'\\' => match self.b.get(i + 1)? {
                    b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't' => i += 2,
                    b'u' => {
                        let hex = self.b.get(i + 2..i + 6)?;
                        if !hex.iter().all(|c| c.is_ascii_hexdigit()) {
                            return None;
                        }
                        i += 6;
                    }
                    _ => return None,
                },
                c if c < 0x20 => return None, // raw control char
                _ => i += 1,
            }
        }
        None
    }

    /// Validate and skip one JSON value (strict grammar).
    fn skip_value(&mut self) -> Scan {
        match self.peek() {
            Some(b'"') => self.read_string_raw().map(|_| ()).ok_or(()),
            Some(b'{' | b'[') => {
                let is_object = self.b[self.i] == b'{';
                self.i += 1;
                if self.skip_depth >= MAX_SKIP_DEPTH {
                    return Err(());
                }
                self.skip_depth += 1;
                let r = if is_object {
                    self.skip_object_rest()
                } else {
                    self.skip_array_rest()
                };
                self.skip_depth -= 1;
                r
            }
            Some(b't') => self.eat_literal(b"true"),
            Some(b'f') => self.eat_literal(b"false"),
            Some(b'n') => self.eat_literal(b"null"),
            Some(b'-' | b'0'..=b'9') => self.skip_number(),
            _ => Err(()),
        }
    }

    fn skip_object_rest(&mut self) -> Scan {
        let mark = self.key_top;
        let mut first = true;
        while next_member(self, &mut first, mark)?.is_some() {
            self.skip_value()?;
        }
        self.key_top = mark;
        Ok(())
    }

    fn skip_array_rest(&mut self) -> Scan {
        let mut first = true;
        while next_element(self, &mut first)? {
            self.skip_value()?;
        }
        Ok(())
    }

    /// Strict JSON number: `-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?`. The
    /// literal must also be a finite double — org.json refuses ±Infinity.
    fn skip_number(&mut self) -> Scan {
        let s = &self.b[self.i..];
        let mut j = usize::from(s.first() == Some(&b'-'));
        match s.get(j) {
            Some(b'0') => j += 1,
            Some(b'1'..=b'9') => {
                j += 1;
                while s.get(j).is_some_and(u8::is_ascii_digit) {
                    j += 1;
                }
            }
            _ => return Err(()),
        }
        if s.get(j) == Some(&b'.') {
            j += 1;
            let digits_from = j;
            while s.get(j).is_some_and(u8::is_ascii_digit) {
                j += 1;
            }
            if j == digits_from {
                return Err(());
            }
        }
        if matches!(s.get(j), Some(b'e' | b'E')) {
            j += 1;
            if matches!(s.get(j), Some(b'+' | b'-')) {
                j += 1;
            }
            let digits_from = j;
            while s.get(j).is_some_and(u8::is_ascii_digit) {
                j += 1;
            }
            if j == digits_from {
                return Err(());
            }
        }
        let finite = std::str::from_utf8(&s[..j])
            .ok()
            .and_then(|t| t.parse::<f64>().ok())
            .is_some_and(|v| v.is_finite());
        if !finite {
            return Err(());
        }
        self.i += j;
        Ok(())
    }
}

/// Next member of an object whose `{` is consumed; yields the key with the
/// cursor on its value, None once `}` is eaten. Strict member grammar: no
/// trailing comma, no comment, and keys are plain strings — an escaped key
/// (`"conte\u006et"`) would name a consumed field after org.json decodes it.
fn next_member<'a>(
    r: &mut Reader<'a>,
    first: &mut bool,
    mark: usize,
) -> Result<Option<&'a [u8]>, ()> {
    if r.eat(b'}') {
        return Ok(None);
    }
    if !*first && !r.eat(b',') {
        return Err(());
    }
    *first = false;
    r.skip_ws();
    let key = r.read_string_raw().ok_or(())?;
    if key.contains(&b'\\') {
        return Err(());
    }
    r.remember_key(mark, key.as_ptr() as usize - r.b.as_ptr() as usize, key)?;
    if !r.eat(b':') {
        return Err(());
    }
    Ok(Some(key))
}

/// Next element of an array whose `[` is consumed; false once `]` is eaten.
fn next_element(r: &mut Reader, first: &mut bool) -> Result<bool, ()> {
    if r.eat(b']') {
        return Ok(false);
    }
    if !*first && !r.eat(b',') {
        return Err(());
    }
    *first = false;
    Ok(true)
}

/// Decode a strict JSON string body. None only for unpaired `\uXXXX`
/// surrogates — text a Rust String cannot hold; org.json then decides.
fn decode_json_string(raw: &[u8]) -> Option<String> {
    let s = std::str::from_utf8(raw).ok()?;
    let Some(first_escape) = s.find('\\') else {
        return Some(s.to_string());
    };
    let mut out = String::with_capacity(s.len());
    out.push_str(&s[..first_escape]);
    let mut it = s[first_escape..].chars();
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
                let cp = u32::from_str_radix(it.by_ref().take(4).collect::<String>().as_str(), 16)
                    .ok()?;
                if (0xDC00..=0xDFFF).contains(&cp) {
                    return None; // lone low surrogate
                }
                if (0xD800..=0xDBFF).contains(&cp) {
                    // high surrogate: a low mate must follow as \uDC00-\uDFFF
                    if it.next()? != '\\' || it.next()? != 'u' {
                        return None;
                    }
                    let lo =
                        u32::from_str_radix(it.by_ref().take(4).collect::<String>().as_str(), 16)
                            .ok()?;
                    if !(0xDC00..=0xDFFF).contains(&lo) {
                        return None;
                    }
                    out.push(char::from_u32(
                        0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00),
                    )?);
                } else {
                    out.push(char::from_u32(cp)?);
                }
            }
            // read_string_raw already rejected every other escape
            _ => return None,
        }
    }
    Some(out)
}

/// A consumed string key: `null` → Null, a decodable string → Value,
/// anything else is not mirrorable (a number or array here is what
/// org.json's optString stringifies — leave that call to it).
fn read_string_field(r: &mut Reader) -> Result<Field, ()> {
    match r.peek() {
        Some(b'"') => {
            let raw = r.read_string_raw().ok_or(())?;
            Ok(Field::Value(decode_json_string(raw).ok_or(())?))
        }
        Some(b'n') if r.eat_null() => Ok(Field::Null),
        _ => Err(()),
    }
}

/// `index`: null, or an i32 integer literal. Doubles and numeric strings
/// are what the loop's `optInt` coerces — those go to org.json.
fn read_index(r: &mut Reader) -> Result<Field<i32>, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    r.skip_ws();
    let s = &r.b[r.i..];
    let mut j = usize::from(s.first() == Some(&b'-'));
    match s.get(j) {
        Some(b'0') => j += 1,
        Some(b'1'..=b'9') => {
            j += 1;
            while s.get(j).is_some_and(u8::is_ascii_digit) {
                j += 1;
            }
        }
        _ => return Err(()),
    }
    // integer literal only: no fraction, no exponent
    if matches!(s.get(j), Some(b'.' | b'e' | b'E')) {
        return Err(());
    }
    let v = std::str::from_utf8(&s[..j])
        .ok()
        .and_then(|t| t.parse::<i32>().ok())
        .ok_or(())?;
    r.i += j;
    Ok(Field::Value(v))
}

/// Parse one SSE data payload (WITHOUT the `data:` prefix, WITHOUT trailing
/// newline). `[DONE]` → DoneMarker. Anything not mirrorable → fallback_needed.
pub fn parse_event(payload: &str) -> SseEvent {
    let payload_t = payload.trim();
    if payload_t == "[DONE]" {
        return SseEvent {
            kind: Kind::DoneMarker,
            ..Default::default()
        };
    }
    let mut r = Reader::new(payload_t.as_bytes());
    let mut ev = SseEvent::default();
    if scan_event(&mut r, &mut ev).is_err() {
        ev = SseEvent {
            fallback_needed: true,
            ..Default::default()
        };
    }
    ev
}

fn scan_event(r: &mut Reader, ev: &mut SseEvent) -> Scan {
    if !r.eat(b'{') {
        return Err(());
    }
    let mark = r.key_top;
    let mut first = true;
    while let Some(key) = next_member(r, &mut first, mark)? {
        match key {
            b"type" => {
                ev.kind = Kind::ResponsesTyped;
                r.skip_value()?;
            }
            b"choices" => ev.choices = read_choices(r)?,
            b"usage" => ev.usage = read_usage(r)?,
            // A non-null top-level `error` is mapped to an LLMError built
            // from the WHOLE event's text — org.json must be the one to see it.
            b"error" => {
                if !r.eat_null() {
                    return Err(());
                }
            }
            _ => r.skip_value()?,
        }
    }
    r.key_top = mark;
    // nothing but whitespace may follow the top-level object
    r.skip_ws();
    if r.i != r.b.len() {
        return Err(());
    }
    Ok(())
}

/// `choices`: `[ { delta?, finish_reason? }, … ]` — only element 0 is read,
/// the rest are validated and dropped.
fn read_choices(r: &mut Reader) -> Result<Field<Vec<Choice>>, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    if !r.eat(b'[') {
        return Err(());
    }
    let mut choices = Vec::new();
    let mut first = true;
    while next_element(r, &mut first)? {
        if choices.is_empty() {
            // A first element that is not an object makes the loop throw at
            // getJSONObject(0) — that must stay org.json's exception to raise.
            if !r.eat(b'{') {
                return Err(());
            }
            choices.push(read_choice(r)?);
        } else {
            r.skip_value()?;
        }
    }
    Ok(Field::Value(choices))
}

fn read_choice(r: &mut Reader) -> Result<Choice, ()> {
    let mark = r.key_top;
    let mut c = Choice::default();
    let mut first = true;
    while let Some(key) = next_member(r, &mut first, mark)? {
        match key {
            b"delta" => c.delta = read_delta(r)?,
            b"finish_reason" => c.finish_reason = read_string_field(r)?,
            _ => r.skip_value()?,
        }
    }
    r.key_top = mark;
    Ok(c)
}

fn read_delta(r: &mut Reader) -> Result<Field<Delta>, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    if !r.eat(b'{') {
        return Err(());
    }
    let mark = r.key_top;
    let mut d = Delta::default();
    let mut first = true;
    while let Some(key) = next_member(r, &mut first, mark)? {
        match key {
            b"content" => d.content = read_string_field(r)?,
            b"reasoning_content" => d.reasoning_content = read_string_field(r)?,
            b"reasoning" => d.reasoning = read_string_field(r)?,
            b"tool_calls" => d.tool_calls = read_tool_calls(r)?,
            _ => r.skip_value()?,
        }
    }
    r.key_top = mark;
    Ok(Field::Value(d))
}

/// `tool_calls`: every element must be an object — anything else and the
/// loop throws at getJSONObject(i), after the side effects of the elements
/// before it. org.json replays that sequence exactly; the scanner must not.
fn read_tool_calls(r: &mut Reader) -> Result<Field<Vec<ToolCall>>, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    if !r.eat(b'[') {
        return Err(());
    }
    let mut calls = Vec::new();
    let mut first = true;
    while next_element(r, &mut first)? {
        if !r.eat(b'{') {
            return Err(());
        }
        calls.push(read_tool_call(r)?);
    }
    Ok(Field::Value(calls))
}

fn read_tool_call(r: &mut Reader) -> Result<ToolCall, ()> {
    let mark = r.key_top;
    let mut tc = ToolCall::default();
    let mut first = true;
    while let Some(key) = next_member(r, &mut first, mark)? {
        match key {
            b"index" => tc.index = read_index(r)?,
            b"id" => tc.id = read_string_field(r)?,
            b"function" => tc.function = read_function(r)?,
            _ => r.skip_value()?, // `type` and friends: not read by the loop
        }
    }
    r.key_top = mark;
    Ok(tc)
}

fn read_function(r: &mut Reader) -> Result<Field<Function>, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    if !r.eat(b'{') {
        return Err(());
    }
    let mark = r.key_top;
    let mut f = Function::default();
    let mut first = true;
    while let Some(key) = next_member(r, &mut first, mark)? {
        match key {
            b"name" => f.name = read_string_field(r)?,
            b"arguments" => f.arguments = read_string_field(r)?,
            _ => r.skip_value()?,
        }
    }
    r.key_top = mark;
    Ok(Field::Value(f))
}

/// `usage`: null, or an object carried as its VERBATIM wire text.
fn read_usage(r: &mut Reader) -> Result<Field, ()> {
    if r.eat_null() {
        return Ok(Field::Null);
    }
    if r.peek() != Some(b'{') {
        return Err(());
    }
    let start = r.i;
    r.skip_value()?;
    Ok(Field::Value(
        String::from_utf8_lossy(&r.b[start..r.i]).into_owned(),
    ))
}

impl SseEvent {
    /// Whether the loop can read ANYTHING off this event. Everything else —
    /// keep-alive deltas, events without `choices` — goes to org.json:
    /// "nothing consumed" must never hide a shape the scanner mis-read.
    /// A JSON `null` counts only where the loop tests presence: the two
    /// reasoning keys set `sawReasoningField` through `has()`.
    pub fn has_consumed_data(&self) -> bool {
        match (&self.choices, &self.usage) {
            (_, Field::Value(_)) => true,
            (Field::Value(choices), _) => choices.first().is_some_and(|c| {
                matches!(c.finish_reason, Field::Value(_))
                    || matches!(&c.delta, Field::Value(d)
                        if matches!(d.content, Field::Value(_))
                            || !d.reasoning_content.is_absent()
                            || !d.reasoning.is_absent()
                            || matches!(d.tool_calls, Field::Value(_)))
            }),
            _ => false,
        }
    }

    /// The bytes handed to Kotlin, or None when the org.json path must run:
    /// not a chat delta, nothing the loop reads, or a fallback.
    pub fn record_for_bridge(&self) -> Option<Vec<u8>> {
        if self.fallback_needed || self.kind != Kind::ChatDelta || !self.has_consumed_data() {
            return None;
        }
        Some(self.to_record())
    }

    /// The consumed subtree as a [record] (layout in the module doc).
    pub fn to_record(&self) -> Vec<u8> {
        let mut e = Encoder::root();
        emit_field(&mut e, record::CHOICES, &self.choices, |e, choices| {
            e.member(record::CHOICES, record::ARRAY);
            e.slot();
            for c in choices {
                e.element(record::OBJECT);
                e.slot();
                emit_field(e, record::DELTA, &c.delta, |e, d| {
                    e.member(record::DELTA, record::OBJECT);
                    e.slot();
                    emit_field(e, record::CONTENT, &d.content, |e, s| {
                        e.put_string(record::CONTENT, s)
                    });
                    emit_field(
                        e,
                        record::REASONING_CONTENT,
                        &d.reasoning_content,
                        |e, s| e.put_string(record::REASONING_CONTENT, s),
                    );
                    emit_field(e, record::REASONING, &d.reasoning, |e, s| {
                        e.put_string(record::REASONING, s)
                    });
                    emit_field(e, record::TOOL_CALLS, &d.tool_calls, |e, calls| {
                        e.member(record::TOOL_CALLS, record::ARRAY);
                        e.slot();
                        for tc in calls {
                            e.element(record::OBJECT);
                            e.slot();
                            emit_field(e, record::INDEX, &tc.index, |e, v| {
                                e.put_int(record::INDEX, *v)
                            });
                            emit_field(e, record::ID, &tc.id, |e, s| e.put_string(record::ID, s));
                            emit_field(e, record::FUNCTION, &tc.function, |e, f| {
                                e.member(record::FUNCTION, record::OBJECT);
                                e.slot();
                                emit_field(e, record::NAME, &f.name, |e, s| {
                                    e.put_string(record::NAME, s)
                                });
                                emit_field(e, record::ARGUMENTS, &f.arguments, |e, s| {
                                    e.put_string(record::ARGUMENTS, s)
                                });
                                e.close();
                            });
                            e.close();
                        }
                        e.close();
                    });
                    e.close();
                });
                emit_field(e, record::FINISH_REASON, &c.finish_reason, |e, s| {
                    e.put_string(record::FINISH_REASON, s)
                });
                e.close();
            }
            e.close();
        });
        emit_field(&mut e, record::USAGE, &self.usage, |e, raw| {
            e.put_bytes(record::USAGE, record::RAW, raw.as_bytes())
        });
        e.close();
        e.out
    }
}

/// Write a [Field] under `key` — Absent writes nothing.
fn emit_field<T>(e: &mut Encoder, key: u8, field: &Field<T>, write: impl FnOnce(&mut Encoder, &T)) {
    match field {
        Field::Absent => {}
        Field::Null => e.put_null(key),
        Field::Value(v) => write(e, v),
    }
}

/// Sequential writer for one [record]; containers are opened with a
/// placeholder count that `close` patches in place.
struct Encoder {
    out: Vec<u8>,
    /// (offset of the pending count slot, members written so far).
    open: Vec<(usize, i32)>,
}

impl Encoder {
    fn root() -> Encoder {
        let mut e = Encoder {
            out: vec![record::FORMAT, record::OBJECT],
            open: Vec::with_capacity(4),
        };
        e.slot();
        e
    }

    /// Reserve the i32 member count of the container just opened.
    fn slot(&mut self) {
        self.open.push((self.out.len(), 0));
        self.out.extend_from_slice(&0i32.to_le_bytes());
    }

    fn bump(&mut self) {
        if let Some(top) = self.open.last_mut() {
            top.1 += 1;
        }
    }

    /// A keyed member's `key tag` prefix.
    fn member(&mut self, key: u8, tag: u8) {
        self.out.push(key);
        self.out.push(tag);
        self.bump();
    }

    /// An unkeyed array element's `tag` prefix.
    fn element(&mut self, tag: u8) {
        self.out.push(tag);
        self.bump();
    }

    fn close(&mut self) {
        if let Some((at, n)) = self.open.pop() {
            self.out[at..at + 4].copy_from_slice(&n.to_le_bytes());
        }
    }

    fn put_null(&mut self, key: u8) {
        self.member(key, record::NULL);
    }

    fn put_int(&mut self, key: u8, v: i32) {
        self.member(key, record::INT);
        self.out.extend_from_slice(&v.to_le_bytes());
    }

    fn put_string(&mut self, key: u8, s: &str) {
        self.put_bytes(key, record::STRING, s.as_bytes());
    }

    fn put_bytes(&mut self, key: u8, tag: u8, bytes: &[u8]) {
        self.member(key, tag);
        self.out
            .extend_from_slice(&(bytes.len() as i32).to_le_bytes());
        self.out.extend_from_slice(bytes);
    }
}
