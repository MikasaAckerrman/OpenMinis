package com.openminis.app.data.model

/**
 * [P-28] Closed failure taxonomy. Retry, fallback, accounting and UI decide
 * by code/reason, never by parsing provider message strings.
 *
 * [reason] is the stable machine-readable reason (also used in logs/events);
 * [retryable] means the same request may succeed after a bounded backoff;
 * [fallbackable] means another provider/model route may recover the turn.
 */
enum class LLMFailureCode(
    val reason: String,
    val retryable: Boolean,
    val fallbackable: Boolean,
) {
    NETWORK("network_error", retryable = true, fallbackable = false),
    TRANSIENT("transient_error", retryable = true, fallbackable = false),
    TIMEOUT("request_timeout", retryable = true, fallbackable = false),
    STREAM_IDLE_TIMEOUT("stream_idle_timeout", retryable = true, fallbackable = false),
    STREAM_TRUNCATED("stream_truncated", retryable = true, fallbackable = false),
    EMPTY_RESPONSE("empty_response", retryable = true, fallbackable = true),
    MODEL_REPETITION_LOOP("model_repetition_loop", retryable = true, fallbackable = false),
    RATE_LIMITED("rate_limited", retryable = true, fallbackable = true),
    INVALID_API_KEY("invalid_api_key", retryable = false, fallbackable = true),
    QUOTA_EXCEEDED("quota_exceeded", retryable = false, fallbackable = true),
    CONTENT_FILTER("content_filter", retryable = false, fallbackable = true),
    PROVIDER_ERROR("provider_error", retryable = false, fallbackable = true),
    DECODING_ERROR("decoding_error", retryable = false, fallbackable = false),
    // [P-20] Local model/request capability validation failed before executor.
    INVALID_REQUEST("invalid_request", retryable = false, fallbackable = false),
    CANCELLED("cancelled", retryable = false, fallbackable = false),
    UNKNOWN("unknown", retryable = false, fallbackable = false),
}
