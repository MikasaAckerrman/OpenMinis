//! miniscore — [W3-subplan] the phone-side hot core for the LLM round:
//! R2 = SSE chunk fast-path scanning (Phase A1, this scaffold), R1 = incremental
//! wire-body rendering (Phase A2). Pure functions, no shared state — safe under
//! 32 concurrent streams by design; the JNI layer owns all state.

pub mod body;
pub mod context;
pub mod sse;

// [W3 Phase B] JNI surface — compiled only under the `jni` feature (see
// jni_glue.rs: the file's inner cfg makes this a no-op without the feature).
mod jni_glue;

#[cfg(test)]
mod body_tests;
#[cfg(test)]
mod context_tests;
#[cfg(test)]
mod context_vectors;
#[cfg(test)]
mod sse_vectors;
#[cfg(test)]
mod tests;
