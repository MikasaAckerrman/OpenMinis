package com.openminis.app.provider

/**
 * [W2-32] Debug preview of a streamed tool-arguments payload.
 *
 * The providers logged `parsedArgs.toString().take(300)`: a full
 * re-serialization of a JSON object that is routinely hundreds of KB, for a
 * 300-character debug line — on every tool call of every round. The wire
 * payload is already materialised in the accumulator, so taking its prefix
 * gives the same diagnostic line without copying the blob a second time.
 *
 * Returns [raw] unchanged when it is short; otherwise the first [max] chars.
 */
internal fun toolArgsLogPreview(raw: CharSequence, max: Int = 300): String =
    if (raw.length <= max) raw.toString() else raw.subSequence(0, max).toString()
