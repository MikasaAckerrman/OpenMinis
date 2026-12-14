package com.openminis.app.tools

/**
 * [W2-20] One pass for file_edit: find AND rebuild at once.
 *
 * The tool used to scan the whole file to count occurrences, then call
 * `String.replace`/`replaceFirst`, which scans it AGAIN — two full passes over
 * a file that can be megabytes, for an edit that usually touches one line.
 *
 * Semantics are exactly Kotlin's `String.replace(old, new)` (all,
 * non-overlapping, left to right) and `replaceFirst(old, new)`.
 *
 * [occurrences] is ALWAYS the total count, even on the replaceFirst path: the
 * tool refuses to edit when the match is not unique ("found N times"), so the
 * count has to prove uniqueness. When replaceFirst sees a second match the
 * rebuilt text is unusable and [text] falls back to the original — the caller
 * errors out and must not write it.
 */
internal data class ReplaceEdit(val text: String, val occurrences: Int)

internal fun replaceWithCount(
    content: String,
    old: String,
    new: String,
    replaceAll: Boolean,
): ReplaceEdit {
    if (old.isEmpty()) return ReplaceEdit(content, 0)
    var count = 0
    var result: StringBuilder? =
        StringBuilder(content.length + (new.length - old.length).coerceAtLeast(0))
    var copiedThrough = 0
    var searchFrom = 0
    while (true) {
        val idx = content.indexOf(old, searchFrom)
        if (idx < 0) break
        count++
        if ((replaceAll || count == 1) && result != null) {
            result.append(content, copiedThrough, idx)
            result.append(new)
            copiedThrough = idx + old.length
        } else {
            // Duplicate on the replaceFirst path: the caller refuses the
            // edit; keep counting to report the exact number.
            result = null
        }
        searchFrom = idx + old.length
    }
    val text = result?.append(content, copiedThrough, content.length)?.toString() ?: content
    return ReplaceEdit(text, count)
}
