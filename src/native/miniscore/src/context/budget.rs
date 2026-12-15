//! [P5-context-native] TokenEstimator + ContextWindowBudget + ContextPolicy —
//! the pure arithmetic twins of `data/TokenEstimator.kt`,
//! `data/ContextWindowBudget.kt` and `data/ContextPolicy.kt`.
//!
//! Keep the arithmetic EXACTLY the Kotlin arithmetic: the shadow gate compares
//! canonical JSON bytes, so a formula change on one side must land on both.
//! Kotlin `Int` math wraps on overflow; the `wrapping_*` calls mirror that.

/// Characters per token for the wire/context estimate (TokenEstimator).
pub const CHARS_PER_TOKEN: f64 = 3.5;

/// zcode's compact buffer (ContextWindowBudget).
pub const COMPACT_BUFFER_TOKENS: i32 = 13_000;

/// Reserve when the model does not declare maxOutputTokens.
pub const DEFAULT_MAX_OUTPUT_TOKENS: i32 = 32_000;

/// Lower bound of the reserve on small windows.
pub const MIN_RESERVE_TOKENS: i32 = 21_000;

/// Tokens for a character count; 0 for 0. Mirrors Kotlin
/// `ceil(chars / 3.5).toInt()` including `Double.toInt()` saturation.
pub fn estimate_of_chars(chars: i64) -> i32 {
    if chars <= 0 {
        return 0;
    }
    let value = (chars as f64 / CHARS_PER_TOKEN).ceil();
    if value >= i32::MAX as f64 {
        i32::MAX
    } else {
        value as i32
    }
}

/// Tokens reserved for the answer on [window]; `max_output_tokens <= 0` means
/// "unknown" and uses the default ceiling.
pub fn reserve_tokens(window: i32, max_output_tokens: i32) -> i32 {
    if window <= 0 {
        return 0;
    }
    let output = if max_output_tokens > 0 {
        max_output_tokens
    } else {
        DEFAULT_MAX_OUTPUT_TOKENS
    };
    let eighth = window.wrapping_mul(8) / 100;
    output.min(MIN_RESERVE_TOKENS.max(eighth))
}

/// Working threshold T = W − reserve − 13K; 0 means "no window known".
pub fn threshold(window: i32, max_output_tokens: i32) -> i32 {
    if window <= 0 {
        return 0;
    }
    window
        .wrapping_sub(reserve_tokens(window, max_output_tokens))
        .wrapping_sub(COMPACT_BUFFER_TOKENS)
        .max(0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CheckResult {
    Ok,
    NeedsCompact,
    Exhausted,
}

impl CheckResult {
    pub fn as_str(self) -> &'static str {
        match self {
            CheckResult::Ok => "OK",
            CheckResult::NeedsCompact => "NEEDS_COMPACT",
            CheckResult::Exhausted => "EXHAUSTED",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContextPolicy {
    pub offload_threshold: i32,
    pub offload_target: i32,
    pub compact_threshold: i32,
    pub auto_compact_threshold: i32,
    pub exhausted_only: bool,
    pub manual_compact_allowed: bool,
}

impl ContextPolicy {
    /// Auto-mode ACTION line (`auto_compact_threshold`, the pre-P2 headroom).
    pub fn check(&self, estimated_tokens: i32, context_window: i32) -> CheckResult {
        if self.auto_compact_threshold > 0 && estimated_tokens >= self.auto_compact_threshold {
            return CheckResult::NeedsCompact;
        }
        self.exhausted_or_ok(estimated_tokens, context_window)
    }

    /// WARNING line (`compact_threshold`, the working budget T).
    pub fn check_warning(&self, estimated_tokens: i32, context_window: i32) -> CheckResult {
        if self.compact_threshold > 0 && estimated_tokens >= self.compact_threshold {
            return CheckResult::NeedsCompact;
        }
        self.exhausted_or_ok(estimated_tokens, context_window)
    }

    fn exhausted_or_ok(&self, estimated_tokens: i32, context_window: i32) -> CheckResult {
        if self.exhausted_only {
            let exhaust_line = if self.offload_threshold > 0 {
                self.offload_threshold
            } else {
                context_window.wrapping_mul(9) / 10
            };
            if estimated_tokens >= exhaust_line {
                return CheckResult::Exhausted;
            }
        }
        CheckResult::Ok
    }

    pub fn should_offload(&self, estimated_tokens: i32) -> bool {
        self.offload_threshold > 0 && estimated_tokens >= self.offload_threshold
    }
}

/// Four tiers keyed off the window, mirroring `ContextPolicy.forContextWindow`.
pub fn policy_for_context_window(context_window: i32, max_output_tokens: i32) -> ContextPolicy {
    if context_window < 32_000 {
        ContextPolicy {
            offload_threshold: 0,
            offload_target: 0,
            compact_threshold: 0,
            auto_compact_threshold: 0,
            exhausted_only: true,
            manual_compact_allowed: false,
        }
    } else if context_window < 64_000 {
        ContextPolicy {
            offload_threshold: context_window.wrapping_sub(10_000),
            offload_target: context_window.wrapping_sub(15_000),
            compact_threshold: 0,
            auto_compact_threshold: 0,
            exhausted_only: true,
            manual_compact_allowed: true,
        }
    } else if context_window < 128_000 {
        ContextPolicy {
            offload_threshold: context_window.wrapping_sub(20_000),
            offload_target: context_window.wrapping_sub(30_000),
            compact_threshold: threshold(context_window, max_output_tokens),
            auto_compact_threshold: context_window.wrapping_sub(10_000),
            exhausted_only: false,
            manual_compact_allowed: true,
        }
    } else {
        ContextPolicy {
            offload_threshold: context_window.wrapping_sub(40_000),
            offload_target: context_window.wrapping_sub(60_000),
            compact_threshold: threshold(context_window, max_output_tokens),
            auto_compact_threshold: context_window.wrapping_sub(20_000),
            exhausted_only: false,
            manual_compact_allowed: true,
        }
    }
}
