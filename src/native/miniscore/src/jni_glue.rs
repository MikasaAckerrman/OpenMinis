//! [W3 Phase B] JNI surface for the Kotlin bridge (MinisCore.kt).
//!
//! Compiles ONLY under the `jni` cargo feature: CI `cargo test` (default
//! features) never builds it, a dedicated CI step runs `cargo test
//! --features jni` on the host so this glue cannot rot, the APK build
//! (build.yml Phase C) enables it for both Android ABIs, and CI's JNI smoke
//! (tools/jni_smoke) drives the host .so behind these very symbol names.
//!
//! Contracts:
//! - Pure ByteArray in/out — standard UTF-8 both ways; JNI String crossing
//!   (modified UTF-8, surrogate re-encoding of supplementary chars) is
//!   deliberately NOT used anywhere near chat text.
//! - Null on ANY failure: bad UTF-8, renderer error, or a Rust panic
//!   (catch_unwind — in-process cdylib must never unwind across the ABI or
//!   abort the app). Kotlin's gate sees null → falls back to org.json and
//!   auto-disables. Correctness is delegated, never assumed.

#![cfg(feature = "jni")]

use jni::objects::{JByteArray, JObject};
use jni::sys::jbyteArray;
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

type Outcome = Result<Option<Vec<u8>>, jni::errors::Error>;

/// SSE event payload (UTF-8 bytes of the text after `data:`) → the binary
/// tree-record of the consumed subtree (see sse::SseEvent::to_record), or
/// null when the payload is not mirrorable (fallback, nothing the loop
/// reads, not a chat delta) or anything fails.
#[no_mangle]
pub extern "system" fn Java_com_openminis_app_nativecore_MinisCore_nativeParseSse(
    mut env: JNIEnv<'_>,
    _thiz: JObject,
    payload: JByteArray,
) -> jbyteArray {
    guarded(&mut env, |env| {
        let bytes = env.convert_byte_array(payload)?;
        // Not valid UTF-8 → Kotlin's org.json path decides.
        match std::str::from_utf8(&bytes) {
            Ok(s) => Ok(crate::sse::parse_event(s).record_for_bridge()),
            Err(_) => Ok(None),
        }
    })
}

/// Header + messages record streams → the full openai-chat wire body
/// (see body::render_body_openai). Null on any malformed stream or panic.
#[no_mangle]
pub extern "system" fn Java_com_openminis_app_nativecore_MinisCore_nativeRenderBody(
    mut env: JNIEnv<'_>,
    _thiz: JObject,
    header: JByteArray,
    messages: JByteArray,
) -> jbyteArray {
    guarded(&mut env, |env| {
        let header = env.convert_byte_array(header)?;
        let messages = env.convert_byte_array(messages)?;
        Ok(crate::body::render_body_openai(&header, &messages).ok())
    })
}

/// [P5-context-native] One context op: JSON request bytes → canonical JSON
/// response bytes (see context/mod.rs for op codes and schema). Null on bad
/// UTF-8, malformed JSON, unknown op, bad field or any panic.
#[no_mangle]
pub extern "system" fn Java_com_openminis_app_nativecore_MinisCore_nativeContextOp(
    mut env: JNIEnv<'_>,
    _thiz: JObject,
    op: jni::sys::jint,
    input: JByteArray,
) -> jbyteArray {
    guarded(&mut env, |env| {
        let input = env.convert_byte_array(input)?;
        Ok(crate::context::run(op, &input).ok())
    })
}

/// Test hook (debug builds only — never in the APK): a deliberate panic
/// behind the same [guarded] wrapper. tools/jni_smoke proves it comes back
/// as null and leaves the JVM alive.
#[cfg(debug_assertions)]
#[no_mangle]
pub extern "system" fn Java_com_openminis_app_nativecore_MinisCore_nativePanicForTest(
    mut env: JNIEnv<'_>,
    _thiz: JObject,
) -> jbyteArray {
    guarded(&mut env, |_| -> Outcome {
        panic!("miniscore: deliberate panic (JNI smoke test)")
    })
}

/// The one way in: every entry point runs its body under catch_unwind. A
/// Rust panic — or a pending JNI exception — ends as a null return, exactly
/// like an ordinary failure; nothing here can abort the app.
fn guarded(env: &mut JNIEnv, body: impl FnOnce(&mut JNIEnv) -> Outcome) -> jbyteArray {
    let result = catch_unwind(AssertUnwindSafe(|| body(env)))
        .unwrap_or(Err(jni::errors::Error::JavaException));
    into_array(env, result)
}

fn into_array(env: &mut JNIEnv, result: Outcome) -> jbyteArray {
    match result {
        Ok(Some(bytes)) => match env.byte_array_from_slice(&bytes) {
            Ok(arr) => arr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        _ => std::ptr::null_mut(),
    }
}
