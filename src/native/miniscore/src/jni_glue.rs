//! [W3 Phase B] JNI surface for the Kotlin bridge (MinisCore.kt).
//!
//! Compiles ONLY under the `jni` cargo feature: CI `cargo test` (default
//! features) never builds it, a dedicated CI step runs `cargo test
//! --features jni` on the host so this glue cannot rot, and the APK build
//! (build.yml Phase C) enables it for both Android ABIs.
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

/// SSE event payload (UTF-8 bytes of the text after `data:`) → compact JSON
/// of the consumed fields (see sse::SseEvent::to_compact_json), or null when
/// the shape is unrecognized (fallback_needed) or anything fails.
#[no_mangle]
pub extern "system" fn Java_com_openminis_app_nativecore_MinisCore_nativeParseSse(
    mut env: JNIEnv<'_>,
    _thiz: JObject,
    payload: JByteArray,
) -> jbyteArray {
    let result: Outcome = catch_unwind(AssertUnwindSafe(|| {
        let bytes = env.convert_byte_array(payload)?;
        match std::str::from_utf8(&bytes) {
            Ok(s) => {
                let event = crate::sse::parse_event(s);
                if event.fallback_needed {
                    Ok(None)
                } else {
                    Ok(Some(event.to_compact_json().into_bytes()))
                }
            }
            // Not valid UTF-8 → Kotlin's org.json path decides.
            Err(_) => Ok(None),
        }
    }))
    .unwrap_or(Err(jni::errors::Error::JavaException));
    into_array(&mut env, result)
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
    let result: Outcome = catch_unwind(AssertUnwindSafe(|| {
        let header = env.convert_byte_array(header)?;
        let messages = env.convert_byte_array(messages)?;
        Ok(crate::body::render_body_openai(&header, &messages).ok())
    }))
    .unwrap_or(Err(jni::errors::Error::JavaException));
    into_array(&mut env, result)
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
