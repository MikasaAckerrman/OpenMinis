//! [P5-context-native] Cross-language parity vectors.
//!
//! The single stored copy lives in `src/shared/context/context_vectors.json`:
//! each entry is `{id, op, input, expected}` where `input` and `expected` are
//! the canonical JSON strings. The Kotlin `ContextNativeVectorsTest` proves
//! the Kotlin reference (TokenEstimator / ContextWindowBudget / ContextPolicy
//! / ContextLiveDiet / ImageCountDiet) and `ContextCodec` produce the same
//! input and expected bytes; this test proves the Rust context kernel returns
//! the stored expected bytes for the stored input. The JNI smoke drives the
//! same entry point across the real `.so`.

use super::context::{json, run};

const VECTOR_FILE: &str = include_str!("../../../shared/context/context_vectors.json");

#[test]
fn kotlin_vectors_are_what_the_context_core_returns() {
    let root = json::parse(VECTOR_FILE).expect("vector file is valid JSON");
    let vectors = root
        .get("vectors")
        .and_then(|v| v.as_array())
        .expect("vectors array");
    assert!(vectors.len() >= 20, "vector list shrank: {}", vectors.len());
    for v in vectors {
        let id = v.get("id").and_then(|x| x.as_str()).expect("id");
        let op = v.get("op").and_then(|x| x.as_i64()).expect("op") as i32;
        let input = v.get("input").and_then(|x| x.as_str()).expect("input");
        let expected = v
            .get("expected")
            .and_then(|x| x.as_str())
            .expect("expected");
        let out = run(op, input.as_bytes()).unwrap_or_else(|e| panic!("{id}: {e:?}"));
        let actual = String::from_utf8(out).expect("utf8 output");
        assert_eq!(actual, expected, "vector drift: {id}");
    }
}
