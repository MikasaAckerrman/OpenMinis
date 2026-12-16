//! [W3-D1] Cross-language contract vectors for the SSE bridge record.
//!
//! The single stored copy of the vectors lives in the Kotlin test
//! (`SseNativeTest.kt`: wire payload + record hex, one `V("""…""", "…")`
//! line each). Rust reads that file and proves the hex IS what this scanner
//! emits today; the Kotlin test proves the same hex decodes to exactly what
//! org.json keeps of the same payload. A layout or scanner change that
//! forgets either side fails `cargo test`.
//!
//! After a deliberate change, regenerate the hex and paste it over the
//! vector list in SseNativeTest.kt:
//!   cargo test regenerate_kotlin_vectors -- --ignored --nocapture

const KOTLIN_TEST: &str = include_str!(
    "../../../android/app/src/test/java/com/openminis/app/provider/openai/SseNativeTest.kt"
);

/// `(payload, record_hex)` per `V("""payload""", "hex")` line.
fn vectors() -> Vec<(String, String)> {
    KOTLIN_TEST
        .lines()
        .filter_map(|line| {
            let rest = line.trim_start().strip_prefix("V(\"\"\"")?;
            let (payload, tail) = rest.split_once("\"\"\", \"")?;
            let hex = tail.trim_end().trim_end_matches(',').strip_suffix("\")")?;
            Some((payload.to_string(), hex.to_string()))
        })
        .collect()
}

fn to_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[test]
fn kotlin_vectors_are_what_the_scanner_emits() {
    let vs = vectors();
    assert!(vs.len() >= 12, "vector list shrank: {}", vs.len());
    for (payload, hex) in &vs {
        let rec = crate::sse::parse_event(payload)
            .record_for_bridge()
            .unwrap_or_else(|| panic!("no record for {payload}"));
        assert_eq!(
            to_hex(&rec).as_str(),
            hex.as_str(),
            "record drift for {payload}"
        );
    }
}

/// Prints the vector list with fresh hex (ignored: regeneration tool).
#[test]
#[ignore]
fn regenerate_kotlin_vectors() {
    for (payload, _) in vectors() {
        let rec = crate::sse::parse_event(&payload)
            .record_for_bridge()
            .expect("vector payload must mirror");
        println!("        V(\"\"\"{payload}\"\"\", \"{}\"),", to_hex(&rec));
    }
}
