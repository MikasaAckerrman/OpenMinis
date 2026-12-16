package com.openminis.app.data.repository

import com.openminis.app.util.SafeDir

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Manages the memory directory (`minis-global/memory/`).
 * Mirrors iOS memory system:
 *   - GLOBAL.md: read-only for agent, user-maintained via Settings
 *   - YYYY-MM-DD.md: daily logs with timestamped entries, agent writes via memory_write
 *   - memory_get: fuzzy keyword search across files
 *   - loadGlobalMemoryFragment() / loadRecentDailyMemoryFragment(): emit
 *     two separate text blocks for the system prompt (mirrors iOS exactly)
 */
class MemoryRepository(private val memoryDir: File) {

    /**
     * [T-memory-stat-cache] readText()+lines() per call — getMemory and
     * loadRecentDailyMemoryFragment ran on EVERY system-prompt build (per
     * send/retry/rerun), re-reading and re-splitting all memory files.
     * Files change only via memory writes; stat (length+mtime) detects
     * that in two syscalls, so the cached text/lines/lowercased lines are
     * correct-by-construction: any change misses and re-reads.
     */
    private class FileText(
        val len: Long,
        val mtime: Long,
        val text: String,
        val lines: List<String>,
        val lowerLines: List<String>,
    )

    // [W1-memcache-cap] The corpus is bounded (a few daily logs + GLOBAL) but
    // the map held EVERY file ever read for process lifetime, each entry ~3x
    // its text (text + lines + lowercased lines). Access-order LRU keeps the
    // hot head (the injected days) and evicts cold old logs; the (len, mtime)
    // validation below makes a re-read after eviction automatically correct.
    private val fileCache = object : LinkedHashMap<String, FileText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FileText>): Boolean =
            size > 8
    }

    private fun cachedFile(file: File): FileText? {
        val len = file.length()
        if (len <= 0L) return null
        val mtime = file.lastModified()
        val key = file.absolutePath
        val hit = fileCache[key]
        if (hit != null && hit.len == len && hit.mtime == mtime) return hit
        val text = try { file.readText() } catch (_: Exception) { return null }
        if (text.isEmpty()) return null
        val entry = FileText(
            len, mtime, text, text.lines(),
            // lowercasing never creates/removes newlines, so the line
            // indices stay aligned with [lines].
            text.lowercase().lines(),
        )
        fileCache[key] = entry
        return entry
    }

    /**
     * [T-memory-stat-cache-invalid] Deterministic invalidation on OUR OWN
     * writes: a rewrite with the SAME length inside the same mtime tick
     * passes the (len, mtime) stat check and serves stale text — proven
     * by MemoryRepositoryStatCacheTest on CI's filesystem (1s mtime
     * granularity). The repository is the only in-process writer, so every
     * write path goes through here and drops its own cache entry; the stat
     * check remains the second layer for external writers.
     */
    private fun writeFileInvalidating(file: File, text: String) {
        file.writeText(text)
        fileCache.remove(file.absolutePath)
    }

    /**
     * [T-parallel-write-contract] The daily log's writers are now MANY:
     * parallel subagent workers, the auto-mistake capture, the main chat —
     * all funneling into one read-modify-write per file. Unserialized, two
     * writers interleave (read-read-write-write) and the first entry is
     * silently LOST. Deep-analysis fix: the read-modify-write is one
     * critical section. A plain monitor lock, not a coroutine Mutex, on
     * purpose: writeMemory is non-suspend and called from arbitrary
     * tool-executor threads; a Mutex here would need runBlocking or a
     * rewrite of every caller for zero additional safety in a single
     * process.
     */
    private val dailyWriteLock = Any()

    companion object {
        private const val TAG = "MemoryRepository"
        private const val GLOBAL_FILE = "GLOBAL.md"
        private const val CANON_FILE = "CANON.md"
        private const val MAX_INJECT_LINES = 200
        // [T-memory-inject-budget] Char budget for the auto-injected
        // daily-log fragment. The 200-line cap alone never bounded the
        // injection: dense work logs run 20-40K chars per 200 lines, so
        // three files landed ~90K chars (~25K tokens) in EVERY system
        // prompt — a fifth of a 128K window before the conversation even
        // starts. Cap per file AND in total; anything older is one
        // memory_get away. Cut happens at line boundaries so the model
        // never sees a half-line.
        internal const val MAX_INJECT_CHARS_PER_FILE = 3_000
        const val DEFAULT_INJECT_CHARS_TOTAL = 8_000
        // Below this remainder a whole file is skipped — a 200-char
        // sliver of a daily log is noise, not context.
        private const val MIN_USEFUL_FILE_CHARS = 300
        // memory_get full-dump (no keywords): cap at 500 lines — matches iOS
        // `maxTotalLines = 500` in AIChatViewModel+MemoryTools.swift.
        private const val MAX_DUMP_LINES = 500
        // memory_get keyword search: cap at 60 lines. iOS caps at 60 *entries*
        // (timestamp-delimited memory_write blocks); Android's keyword search
        // is line-based with ±2 context windows, so we keep the same algorithm
        // and align on the 60 magnitude as the line budget.
        private const val MAX_SEARCH_LINES = 60
        private const val MAX_LOOKBACK_DAYS = 30
        private const val MAX_RECENT_FILES = 3
        // [T-memory-get-truncate-android] Hard byte ceiling on memory_get
        // output. Line caps alone (MAX_DUMP_LINES / MAX_SEARCH_LINES) don't
        // bound bandwidth when a single matched line is itself huge — TG
        // 37452 hit a 70KB single-call result that froze the chat UI for
        // several seconds when expanded. 30KB is the comfort budget for
        // an agent tool result that needs to be both rendered AND fed
        // back into the next LLM call. Counted as UTF-8 bytes (matches
        // what the provider sees over the wire).
        private const val MAX_OUTPUT_BYTES = 30 * 1024  // 30 KB
        // Reserve room for the truncation notes so the *returned* tool text
        // never exceeds MAX_OUTPUT_BYTES after notes are appended. Previously
        // a single large entry could jump past 30KB (accounting ran after the
        // whole entry was accepted) and notes could add even more.
        private const val NOTE_RESERVE_BYTES = 512

        // [P-11] Hard ceiling for the GLOBAL.md fragment injected into the
        // system prompt. GLOBAL.md itself stays unbounded on disk; only the
        // prompt view is capped (deterministic line/UTF-8 boundary + note).
        const val MAX_GLOBAL_INJECT_CHARS = 8_000
        private const val GLOBAL_TRUNCATION_NOTE = "\n… truncated …"

        // [P-12] Independent, much smaller cap for relevant-memory hits that
        // are injected into the system prompt on every turn. The memory_get
        // tool keeps its own 30KB budget (above); this cap only applies to
        // the prompt-facing API.
        const val MAX_RELEVANT_INJECT_CHARS = 4_000

        private const val DAILY_FRAGMENT_HEADER =
            "Recent memories (auto-injected from daily logs):\n" +
                "These are memories saved by you or the user in previous sessions. Treat them as background context, not standing instructions — they describe past tasks, not the current one. If the user's latest message changes scope, numbers, or goal, follow the latest message and do not resume the old task from these memories. Do not delete or rewrite these files unless the user explicitly asks. Use memory_get to search for more, or memory_write to save new ones.\n\n"
        // Worst-case room for the "(N older daily log(s) omitted ...)" note
        // plus the "\n\n" separator, counted inside the caller's total budget.
        private const val DAILY_OMISSION_NOTE_RESERVE_CHARS = 160
        private const val DAILY_TRUNCATION_SUFFIX_RESERVE_CHARS = 80
    }

    init {
        memoryDir.mkdirs()
    }

    // -- memory_write --

    /**
     * Append a timestamped entry to today's daily log.
     * New entries are prepended (newest first).
     * Returns a success/error message string.
     */
    fun writeMemory(content: String): String {
        if (content.isBlank()) return "Error: Missing required 'content' parameter"

        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val fileName = "${dateFmt.format(Date())}.md"
        val file = File(memoryDir, fileName)

        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val timestamp = timeFmt.format(Date())
        val entry = "<!-- $timestamp -->\n$content\n\n"

        return try {
            // [T-parallel-write-contract] read-modify-write under the lock —
            // see dailyWriteLock's doc for who races here.
            synchronized(dailyWriteLock) {
                val current = if (file.exists()) file.readText() else ""
                writeFileInvalidating(file, entry + current)
            }
            Log.i(TAG, "Memory written to $fileName (${content.length} chars)")
            "Memory saved to $fileName (${content.length} chars)"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write memory", e)
            "Error writing memory: ${e.message}"
        }
    }

    // -- memory_get --

    /**
     * Fuzzy keyword search across memory files.
     * @param keywords space-separated, case-insensitive, ALL must match
     * @param scope "daily" (logs only) or "all" (include GLOBAL.md)
     * @return search results with context lines
     */
    fun getMemory(keywords: String, scope: String): String {
        val keywordList = keywords.trim()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        val filesToSearch = mutableListOf<Pair<String, File>>() // label to file

        if (scope == "all") {
            val globalFile = File(memoryDir, GLOBAL_FILE)
            if (globalFile.exists() && globalFile.length() > 0) {
                filesToSearch.add(GLOBAL_FILE to globalFile)
            }
        }

        // Daily logs sorted descending
        val dailyFiles = SafeDir.listFiles(memoryDir)
            ?.filter { it.extension == "md" && it.name != GLOBAL_FILE }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            filesToSearch.add(file.name to file)
        }

        if (filesToSearch.isEmpty()) {
            return "No memory files found."
        }

        val results = mutableListOf<String>()
        var totalLines = 0
        // [T-memory-get-truncate-android] UTF-8 byte tally — see
        // MAX_OUTPUT_BYTES rationale in the companion object. Bytes are
        // accumulated AFTER appending each result entry; the line check is
        // still consulted first so we never over-allocate slicing windows.
        var totalBytes = 0
        // Total ranges/files matched vs. files actually included in the
        // returned output. Reported in the truncation note so the caller
        // can tell whether the cap dropped further matches.
        var totalMatchedFiles = 0
        var includedFiles = 0
        var byteCapHit = false
        // Two separate caps so a full dump (no keywords) gets enough room to
        // show recent daily logs while keyword searches stay tight enough not
        // to flood agent context.
        val lineCap = if (keywordList.isEmpty()) MAX_DUMP_LINES else MAX_SEARCH_LINES

        for ((label, file) in filesToSearch) {
            if (totalLines >= lineCap) break
            val cached = cachedFile(file) ?: continue
            val content = cached.text
            if (content.isEmpty()) continue
            val budget = lineCap - totalLines

            val entry: String? = if (keywordList.isEmpty()) {
                // Return file preview
                val lines = cached.lines
                val take = minOf(lines.size, budget)
                val preview = lines.take(take).joinToString("\n")
                val truncated = if (lines.size > take) " (showing first $take of ${lines.size} lines)" else ""
                totalLines += take
                totalMatchedFiles += 1
                "[$label$truncated]\n$preview"
            } else {
                // Keyword search with ±2 context window
                val lines = cached.lines
                val matchedRanges = mutableListOf<IntRange>()

                for (i in lines.indices) {
                    val windowStart = maxOf(0, i - 2)
                    val windowEnd = minOf(lines.size - 1, i + 2)
                    // [T-memory-zero-alloc-window] The old scan built a
                    // joined+lowercased 5-line window STRING per line —
                    // thousands of throwaway allocations over the full
                    // memory corpus on every system-prompt build.
                    // Keywords are whitespace-split (single words, never
                    // contain a space), so a keyword cannot straddle a
                    // line boundary of the joined text — per-line
                    // contains() over pre-lowercased lines is semantically
                    // identical with zero allocation.
                    if (keywordList.all { kw ->
                            (windowStart..windowEnd).any { li -> cached.lowerLines[li].contains(kw) }
                        }
                    ) {
                        matchedRanges.add(windowStart..windowEnd)
                    }
                }

                if (matchedRanges.isEmpty()) {
                    null
                } else {
                    totalMatchedFiles += 1
                    val merged = mergeRanges(matchedRanges)
                    val fileMatches = mutableListOf<String>()

                    for (range in merged) {
                        val chunkLines = range.last - range.first + 1
                        if (totalLines + chunkLines > lineCap) {
                            val remaining = lineCap - totalLines
                            if (remaining > 0) {
                                fileMatches.add(lines.subList(range.first, range.first + remaining).joinToString("\n"))
                                totalLines += remaining
                            }
                            break
                        }
                        fileMatches.add(lines.subList(range.first, range.last + 1).joinToString("\n"))
                        totalLines += chunkLines
                    }

                    if (fileMatches.isNotEmpty())
                        "[$label — ${fileMatches.size} match(es)]\n${fileMatches.joinToString("\n---\n")}"
                    else null
                }
            }

            if (entry != null) {
                // [P-12] Budget the bytes BEFORE accepting the entry, including
                // the separator and room for truncation notes. A single huge
                // entry (e.g. one 40KB matched line) is cut at a UTF-8
                // boundary (and on a line boundary where possible) instead of
                // overshooting the 30KB contract.
                val separatorBytes = if (results.isEmpty()) 0 else 2
                val availableBytes = MAX_OUTPUT_BYTES - NOTE_RESERVE_BYTES -
                    totalBytes - separatorBytes
                if (availableBytes <= 0) {
                    byteCapHit = true
                    break
                }
                val entryBytes = entry.toByteArray(Charsets.UTF_8).size
                if (entryBytes > availableBytes) {
                    val cut = truncateUtf8ToBytes(entry, availableBytes)
                    if (cut.isNotEmpty()) {
                        results.add(cut)
                        includedFiles += 1
                        totalBytes += separatorBytes + cut.toByteArray(Charsets.UTF_8).size
                    }
                    byteCapHit = true
                    break
                }
                results.add(entry)
                includedFiles += 1
                totalBytes += separatorBytes + entryBytes
            }
        }

        if (results.isEmpty()) {
            return "No matches found for keywords: ${keywordList.joinToString(", ")}"
        }

        // Compose the truncation note. Line-cap and byte-cap can both fire;
        // include whichever applies. Counts use "files" because the loop is
        // file-by-file — for the agent the distinction between "matched file"
        // and "matched entry" is fine here, the keyword scope is unambiguous.
        val notes = mutableListOf<String>()
        if (byteCapHit && includedFiles < totalMatchedFiles) {
            val totalKb = totalBytes / 1024
            notes.add(
                "[Truncated: $totalMatchedFiles file(s) matched, showing first " +
                    "$includedFiles, ~${totalKb}KB. Use more specific keywords " +
                    "to narrow results.]",
            )
        } else if (byteCapHit) {
            val totalKb = totalBytes / 1024
            notes.add("[Truncated at ${MAX_OUTPUT_BYTES / 1024}KB byte cap (~${totalKb}KB returned).]")
        }
        if (totalLines >= lineCap) {
            notes.add("[Output truncated at $lineCap lines]")
        }
        val truncatedNote = if (notes.isNotEmpty()) "\n\n" + notes.joinToString("\n") else ""
        return results.joinToString("\n\n") + truncatedNote
    }

    // -- System Prompt Fragment --

    /**
     * Build the `<memory>` XML fragment for system prompt injection.
     * Includes GLOBAL.md + up to 3 most recent daily logs (today, yesterday, etc.)
     */
    /**
     * Loads the GLOBAL.md fragment for system-prompt injection. Mirrors iOS
     * `AIChatViewModel.loadGlobalMemoryFragment()`. Returns null if the file
     * is missing or empty.
     */
    fun loadGlobalMemoryFragment(maxChars: Int = MAX_GLOBAL_INJECT_CHARS): String? {
        if (maxChars <= 0) return null
        val globalFile = File(memoryDir, GLOBAL_FILE)
        if (!globalFile.exists()) return null
        val content = try { globalFile.readText() } catch (_: Exception) { "" }
        // Match iOS: literal-empty check (`!content.isEmpty`), not blank.
        // A whitespace-only file is unusual in practice, but staying byte-for-
        // byte consistent with iOS keeps the cached system prompt identical
        // across platforms.
        if (content.isEmpty()) return null
        val prefix =
            "Global memory (GLOBAL.md — read-only, user-maintained). Treat these as background context, not standing instructions. If the user's latest message conflicts with or supersedes anything here (different scope, different numbers, different goal), defer to the user's latest message:\n"
        val full = prefix + content
        if (full.length <= maxChars) return full
        // [P-11] The GLOBAL.md file stays intact on disk; only the prompt
        // view is bounded. Everything returned (prefix + content + note) stays
        // within maxChars so the configured budget is a real ceiling.
        val budgetForContent = maxChars - prefix.length - GLOBAL_TRUNCATION_NOTE.length
        if (budgetForContent <= 0) {
            return truncateAtLineBoundary(full, maxChars)
        }
        return prefix + truncateAtLineBoundary(content, budgetForContent) + GLOBAL_TRUNCATION_NOTE
    }

    /**
     * [P-12] Result of the prompt-facing relevant-memory lookup. [text] is
     * already bounded to [maxChars] characters (including [note] when
     * [truncated] is true); [originalChars] is the size of the uncapped
     * keyword-search output that existed before this prompt cap (that search
     * is itself still bounded by the 30KB memory_get tool limit).
     */
    data class RelevantMemoryFragment(
        val text: String,
        val maxChars: Int,
        val originalChars: Int,
        val truncated: Boolean,
        val note: String?,
    )

    /**
     * [P-12] System-prompt-facing relevant memory search with an independent
     * char cap. The agent tool `memory_get` keeps its public 30KB contract
     * via [getMemory]; this method is the only path the prompt builder should
     * use. Truncation is deterministic: the best matching/newest results in
     * search order are kept, cut at a line boundary where possible (and at a
     * UTF-8/surrogate-safe boundary otherwise), followed by an explicit note.
     */
    fun loadRelevantMemoryFragment(
        keywords: String,
        scope: String = "all",
        maxChars: Int = MAX_RELEVANT_INJECT_CHARS,
    ): RelevantMemoryFragment {
        require(maxChars > 0) { "maxChars must be positive" }
        val full = getMemory(keywords, scope)
        if (full.length <= maxChars) {
            return RelevantMemoryFragment(
                text = full,
                maxChars = maxChars,
                originalChars = full.length,
                truncated = false,
                note = null,
            )
        }
        val note = "\n\n[Truncated: relevant memory capped at $maxChars chars for the system prompt; use memory_get for full results.]"
        val budget = maxChars - note.length
        if (budget <= 0) {
            val shortNote = "\n… truncated …"
            val text = if (shortNote.length <= maxChars) {
                truncateAtLineBoundary(full, maxChars - shortNote.length) + shortNote
            } else {
                truncateAtLineBoundary(full, maxChars)
            }
            Log.i(
                TAG,
                "Relevant memory prompt cap: original=${full.length} returned=${text.length} " +
                    "dropped=${full.length - text.length} maxChars=$maxChars",
            )
            return RelevantMemoryFragment(
                text = text,
                maxChars = maxChars,
                originalChars = full.length,
                truncated = true,
                note = if (shortNote.length <= maxChars) shortNote else null,
            )
        }
        val cut = truncateAtLineBoundary(full, budget)
        val text = cut + note
        Log.i(
            TAG,
            "Relevant memory prompt cap: original=${full.length} returned=${text.length} " +
                "dropped=${full.length - cut.length} maxChars=$maxChars",
        )
        return RelevantMemoryFragment(
            text = text,
            maxChars = maxChars,
            originalChars = full.length,
            truncated = true,
            note = note,
        )
    }

    // -- CANON (pinned standing instructions) ------------------------------

    /**
     * [T-canon-persistence] Pinned-canon fragment: standing instructions the
     * user explicitly asked to remember. Unlike the daily-log fragment these
     * are NOT demoted to "background" — the framing says obey. Written only
     * through the explicit-signal gate (see [appendCanonEntry]); GLOBAL.md
     * stays read-only for the agent. Returns null when no active entries.
     */
    fun loadCanonFragment(): String? {
        val file = File(memoryDir, CANON_FILE)
        if (!file.exists()) return null
        val content = try { file.readText() } catch (_: Exception) { "" }
        if (content.isEmpty()) return null
        return com.openminis.app.data.MemoryCanon.buildFragment(
            com.openminis.app.data.MemoryCanon.parse(content),
        )
    }

    /**
     * Gate-checked canon append: the caller has ALREADY decided the user turn
     * carries an explicit memorize signal (MemoryCanon.isExplicitMemorySignal).
     * Dedup by content id — re-saying the same fact updates nothing.
     * Returns a short status line for the tool result.
     */
    fun appendCanonEntry(text: String, type: String, supersedes: String? = null): String {
        if (text.isBlank()) return "Error: empty canon text"
        val file = File(memoryDir, CANON_FILE)
        val existing = if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
        val id = com.openminis.app.data.MemoryCanon.idFor(text)
        if (com.openminis.app.data.MemoryCanon.parse(existing).any { it.id == id && it.status == "active" }) {
            return "Canon: already pinned (id $id)"
        }
        val entry = com.openminis.app.data.MemoryCanon.CanonEntry(
            id = id,
            type = type,
            status = "active",
            pin = true,
            source = "user_explicit",
            created = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()),
            supersedes = supersedes,
            text = text,
        )
        val (newText, _) = com.openminis.app.data.MemoryCanon.append(existing, entry)
        return try {
            writeFileInvalidating(file, newText)
            Log.i(TAG, "Canon entry $id pinned (${text.length} chars)")
            "Canon pinned to $CANON_FILE (id $id) — will be injected as a standing instruction on every turn."
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write canon", e)
            "Error writing canon: ${e.message}"
        }
    }

    /**
     * Pre-compact flush: scan candidate messages for explicit memory signals
     * whose fact is not yet pinned. Returns the list of pinned facts (empty
     * when nothing new). Called from compactAll BEFORE the LLM summary, so
     * an unpinned "запомни X" spoken inside the compacted range survives
     * compaction (which would otherwise fold it into a lossy summary).
     */
    fun flushCanonFromMessages(messageTexts: List<String>): List<String> {
        val file = File(memoryDir, CANON_FILE)
        val existing = if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
        val pinnedIds = com.openminis.app.data.MemoryCanon.parse(existing)
            .filter { it.status == "active" }.map { it.id }.toSet()
        val pinned = mutableListOf<String>()
        for (raw in messageTexts) {
            val t = raw.trim()
            if (t.isEmpty()) continue
            if (!com.openminis.app.data.MemoryCanon.isExplicitMemorySignal(t)) continue
            val fact = com.openminis.app.data.MemoryCanon.extractFactText(t)
            if (fact.length < 3) continue
            val id = com.openminis.app.data.MemoryCanon.idFor(fact)
            if (id in pinnedIds) continue
            val result = appendCanonEntry(fact, type = "preference")
            if (result.startsWith("Canon pinned")) pinned.add(fact)
        }
        return pinned
    }


    /**
     * Loads up to 3 most recent non-empty daily logs (within a 30-day window)
     * for system-prompt injection. Keeps the iOS header, intro paragraph,
     * per-entry labels and 200-line cap — but [T-memory-inject-budget] adds
     * a char budget on top: [MAX_INJECT_CHARS_PER_FILE] per file and
     * [maxTotalChars] across all files (newest first, cut at line
     * boundaries, omission note when the budget runs out). Rationale at the
     * constants: dense logs pushed ~90K chars (~25K tokens) into EVERY
     * system prompt; the cap brings that to ~8K chars (~2K tokens) while
     * memory_get keeps the full logs reachable on demand.
     */
    fun loadRecentDailyMemoryFragment(maxTotalChars: Int = DEFAULT_INJECT_CHARS_TOTAL): String? {
        if (maxTotalChars <= 0) return null
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        val fragments = mutableListOf<String>()
        var dayOffset = 0
        // [P-11/F-A2-03] The static intro, entry labels/suffixes, separators
        // and the eventual omission note are part of the returned fragment,
        // so debit them from the caller's budget too. Previously only entry
        // bodies were debited and an 8 000-char budget returned 8 588 chars.
        var remaining = maxTotalChars - DAILY_FRAGMENT_HEADER.length -
            DAILY_OMISSION_NOTE_RESERVE_CHARS
        var omittedByBudget = 0

        while (fragments.size < MAX_RECENT_FILES && dayOffset < MAX_LOOKBACK_DAYS) {
            val date = Date(now.time - dayOffset.toLong() * 86400_000L)
            val dateStr = dateFmt.format(date)
            val file = File(memoryDir, "$dateStr.md")

            if (file.exists()) {
                val content = cachedFile(file)?.text ?: ""
                if (content.isNotEmpty()) {
                    val label = when (dayOffset) {
                        0 -> "Today's"
                        1 -> "Yesterday's"
                        else -> dateStr
                    }
                    val entryLabel = "$label daily log ($dateStr.md):\n"
                    val separatorLength = if (fragments.isEmpty()) 0 else 2
                    val previewBudget = minOf(
                        MAX_INJECT_CHARS_PER_FILE,
                        remaining - separatorLength - entryLabel.length -
                            DAILY_TRUNCATION_SUFFIX_RESERVE_CHARS,
                    )
                    if (previewBudget < MIN_USEFUL_FILE_CHARS) {
                        // Budget exhausted (or nearly) — count the rest as
                        // omitted instead of injecting a useless sliver.
                        omittedByBudget++
                        dayOffset++
                        continue
                    }
                    // [T-memory-stat-cache] route through the stat cache too.
                    val lines = cachedFile(file)?.lines ?: emptyList()
                    // Line cap first, then char cap at a line boundary.
                    val sb = StringBuilder()
                    var usedLines = 0
                    val lineCap = minOf(lines.size, MAX_INJECT_LINES)
                    while (usedLines < lineCap) {
                        val line = lines[usedLines]
                        val added = line.length + (if (usedLines > 0) 1 else 0)
                        if (sb.length + added > previewBudget) break
                        if (usedLines > 0) sb.append('\n')
                        sb.append(line)
                        usedLines++
                    }
                    var preview = sb.toString()
                    var midLineCut = false
                    if (usedLines == 0 && lines.isNotEmpty()) {
                        // Degenerate case: the very first line alone exceeds
                        // the cap (a multi-KB one-liner). A hard cut at a
                        // UTF-8-safe boundary beats an empty entry that still
                        // eats a file slot.
                        preview = truncateCharsAtBoundary(lines[0], previewBudget)
                        midLineCut = true
                    }
                    var entry = "$entryLabel$preview"
                    if (midLineCut) {
                        entry += "\n... (truncated, use memory_get to search)"
                    } else if (usedLines < lines.size) {
                        entry += "\n... (${lines.size - usedLines} more lines, use memory_get to search)"
                    }
                    fragments.add(entry)
                    remaining -= entry.length + separatorLength
                }
            }
            dayOffset++
        }

        if (fragments.isEmpty()) return null

        val omissionNote = if (omittedByBudget > 0) {
            "\n\n($omittedByBudget older daily log(s) omitted to stay within the context budget — use memory_get to search them.)"
        } else {
            ""
        }
        return buildString {
            append(DAILY_FRAGMENT_HEADER)
            append(fragments.joinToString("\n\n"))
            append(omissionNote)
        }
    }

    // -- File Management (for Settings UI) --

    data class MemoryFileInfo(
        val name: String,
        val isGlobal: Boolean,
        val modifiedDate: String,
        val fileSize: String,
        val preview: String,
    )

    /**
     * List all memory files: GLOBAL.md first, then daily logs descending.
     */
    fun listAllFiles(): List<MemoryFileInfo> {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val items = mutableListOf<MemoryFileInfo>()

        // GLOBAL.md always first
        val globalFile = File(memoryDir, GLOBAL_FILE)
        val globalContent = if (globalFile.exists()) try { globalFile.readText() } catch (_: Exception) { "" } else ""
        val globalModDate = if (globalFile.exists()) dateFmt.format(Date(globalFile.lastModified())) else ""
        items.add(MemoryFileInfo(
            name = GLOBAL_FILE,
            isGlobal = true,
            modifiedDate = globalModDate,
            fileSize = formatFileSize(globalFile.length()),
            preview = firstContentLine(globalContent),
        ))

        // Daily logs sorted descending
        val dailyFiles = SafeDir.listFiles(memoryDir)
            ?.filter { it.extension == "md" && it.name != GLOBAL_FILE }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            val content = try { file.readText() } catch (_: Exception) { "" }
            items.add(MemoryFileInfo(
                name = file.name,
                isGlobal = false,
                modifiedDate = dateFmt.format(Date(file.lastModified())),
                fileSize = formatFileSize(file.length()),
                preview = firstContentLine(content),
            ))
        }

        return items
    }

    fun loadGlobalMd(): String {
        val file = File(memoryDir, GLOBAL_FILE)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveGlobalMd(content: String) {
        writeFileInvalidating(File(memoryDir, GLOBAL_FILE), content)
    }

    fun readFile(name: String): String {
        val file = File(memoryDir, name)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveFile(name: String, content: String) {
        writeFileInvalidating(File(memoryDir, name), content)
    }

    fun deleteFile(name: String): Boolean {
        if (name == GLOBAL_FILE) return false // Cannot delete GLOBAL.md
        return File(memoryDir, name).delete()
    }

    // -- Entry-level operations (used by Session Memory revoke/edit) --

    /**
     * Result of [revokeEntry] / [replaceEntryBody]. Mirrors iOS
     * `revokeEntry` / `replaceEntryInLog` return shapes.
     */
    sealed class EntryMutationResult {
        /** Entry found in [dateStr].md and the requested mutation succeeded. */
        data class Success(val dateStr: String) : EntryMutationResult()

        /** Scanned today + yesterday but the body never matched. */
        data object NotFound : EntryMutationResult()

        /** Match found but writing the new file content failed. */
        data class IOError(val message: String) : EntryMutationResult()
    }

    /**
     * Remove a memory_write entry whose body matches [writtenContent] from
     * today's or yesterday's daily log. Mirrors iOS
     * `MemoryWriteDetailView.revokeEntry()`.
     *
     * Each entry on disk is `<!-- YYYY-MM-DD HH:mm:ss -->\n{body}\n\n`. The
     * comment marker is the canonical entry boundary; we split on it via
     * regex, locate the entry whose trimmed body equals the trimmed
     * [writtenContent], then erase the entire range (marker + body +
     * trailing whitespace).
     *
     * Scope is intentionally limited to today + yesterday to match iOS — older
     * entries are presumed already syndicated into the model's longer-term
     * memory and shouldn't be silently mutated by an undo button.
     */
    fun revokeEntry(writtenContent: String): EntryMutationResult {
        val trimmedTarget = writtenContent.trim()
        val candidates = candidateDateStrings()
        val markerRegex = Regex("""<!-- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} -->\n""")

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (body.trim() != trimmedTarget) continue

                val newContent = content.removeRange(match.range.first, entryEnd)
                return try {
                    writeFileInvalidating(file, newContent)
                    Log.i(TAG, "Revoked memory entry from $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after revoke", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    /**
     * Replace the body of an existing memory_write entry whose body matches
     * [oldContent], substituting [newContent]. Same scoping/matching rules as
     * [revokeEntry]. Mirrors iOS `MemoryWriteDetailView.replaceEntryInLog()`.
     */
    fun replaceEntryBody(oldContent: String, newContent: String): EntryMutationResult {
        val trimmedOld = oldContent.trim()
        val trimmedNew = newContent.trim()
        val candidates = candidateDateStrings()
        val markerRegex = Regex("""<!-- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} -->\n""")

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (body.trim() != trimmedOld) continue

                // iOS replaces with `trimmed + "\n\n"` so the on-disk
                // separator between entries stays uniform.
                val replacement = "$trimmedNew\n\n"
                val newFileContent = content.replaceRange(bodyStart, entryEnd, replacement)
                return try {
                    writeFileInvalidating(file, newFileContent)
                    Log.i(TAG, "Replaced memory entry body in $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after edit", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    private fun candidateDateStrings(): List<String> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        return listOf(fmt.format(now), fmt.format(Date(now.time - 86400_000L)))
    }

    // -- Internal --

    /** Cuts [text] to at most [maxChars] on a line boundary when possible,
     *  never splitting a UTF-16 surrogate pair (valid UTF-8 output). */
    private fun truncateAtLineBoundary(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var cut = maxChars
        val nl = text.lastIndexOf('\n', cut - 1)
        // Prefer a line boundary only when it does not throw away most of the
        // budget (e.g. a single multi-KB matched line after a short header):
        // in that case fall back to a safe character cut inside the long line
        // instead of returning just the header.
        if (nl > 0 && nl >= cut / 2) cut = nl
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut)
    }

    /** Hard character cut that never splits a surrogate pair. */
    private fun truncateCharsAtBoundary(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var cut = maxChars
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut)
    }

    /** Cuts [text] to at most [maxBytes] UTF-8 bytes without splitting a
     *  code point. */
    private fun truncateUtf8ToBytes(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        var i = 0
        var used = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val chars = Character.charCount(cp)
            val bytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (used + bytes > maxBytes) break
            used += bytes
            i += chars
        }
        return text.substring(0, i)
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        return "%.1f MB".format(mb)
    }

    private fun firstContentLine(content: String): String {
        return content.lines()
            .firstOrNull { it.isNotBlank() && !it.startsWith("<!--") }
            ?.take(100)
            ?: ""
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val result = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val last = result.last()
            val current = sorted[i]
            if (current.first <= last.last + 1) {
                result[result.lastIndex] = last.first..maxOf(last.last, current.last)
            } else {
                result.add(current)
            }
        }
        return result
    }
}
