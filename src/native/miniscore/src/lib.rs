//! miniscore — [W3-subplan] the phone-side hot core for the LLM round:
//! R2 = SSE chunk fast-path scanning (Phase A1, this scaffold), R1 = incremental
//! wire-body rendering (Phase A2). Pure functions, no shared state — safe under
//! 32 concurrent streams by design; the JNI layer owns all state.

pub mod body;
pub mod sse;

#[cfg(test)]
mod body_tests;
#[cfg(test)]
mod tests;
