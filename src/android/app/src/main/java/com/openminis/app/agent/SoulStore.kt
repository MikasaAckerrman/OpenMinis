package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-soul-md] Persistent personality / identity file mirroring iOS
 * SoulStore (`src/ios/Agent/Session/SoulStore.swift`, commit 6370d5a).
 *
 * SOUL.md lives next to GLOBAL.md and the daily memory logs under
 * `<filesDir>/minis-global/memory/`. Format: YAML frontmatter delimited
 * by `---` followed by a Markdown body. The body becomes Layer 1 of the
 * system prompt; `name` + `emoji` drive the chat assistant bubble header.
 *
 * Components below mirror iOS one-for-one:
 *   - [SoulMetadata]  – four-field struct (name/emoji/style/lang)
 *   - [SoulFile]      – metadata + body pair
 *   - [SoulMDParser]  – lossless-ish parse / serialize
 *   - [SoulStore]     – file I/O, default content, fallback identity,
 *                       cachedMetadata + onChanged listener
 *   - [SystemPromptBuilder] – injection-scrubbed identitySection() for the
 *                             agent system prompt
 */

data class SoulMetadata(
    val name: String,
    /**
     * Raw `emoji` value as it appears in SOUL.md's YAML frontmatter.
     *
     * Kept ONLY for round-trip preservation when serializing back to disk:
     * a user might have set a custom emoji on another platform / older
     * build, and we don't want to silently overwrite their file when
     * Settings → Save runs on this device.
     *
     * **Do NOT use this for UI.** All UI surfaces (Settings preview,
     * chat bubble header) must read [displayEmoji] instead, which is
     * locked to the canonical ✨ sparkle. This decision matches the
     * iOS rollback of the emoji-customization field.
     */
    val emoji: String,
    val style: String,
    /** `"auto"`, `"zh"`, `"en"`, or any free-form tag. */
    val lang: String,
) {
    /**
     * The emoji the user actually sees in Settings preview + chat bubble
     * header. Locked to ✨ regardless of what's in the SOUL.md file —
     * the emoji-customization field was removed without breaking
     * file-format compatibility.
     */
    val displayEmoji: String get() = DISPLAY_EMOJI

    companion object {
        /** Locked identity emoji shown in every UI surface. */
        const val DISPLAY_EMOJI = "✨"

        val DEFAULT = SoulMetadata(
            name = "Minis",
            // Default emoji is intentionally empty — UI uses the fixed
            // [displayEmoji] sparkle and [SoulMDParser.serialize] no longer
            // writes the `emoji:` line. The field is kept on the struct only
            // so the parser can round-trip an `emoji: "..."` line that
            // survives in an old user-authored SOUL.md; the next save drops
            // it on disk too.
            emoji = "",
            style = "",
            lang = "auto",
        )
    }
}

data class SoulFile(val metadata: SoulMetadata, val body: String)

/**
 * Lightweight YAML-frontmatter parser. Intentionally NOT a real YAML
 * implementation — only handles the four keys used by SOUL.md, each on
 * its own line in `key: "value"` form. Designed to be lossless enough
 * that `serialize(parse(s)) == s` for files this app writes itself.
 */
object SoulMDParser {

    fun parse(source: String): SoulFile {
        val trimmedLeading = source.dropWhile { it == '\n' || it == '\r' }
        if (!trimmedLeading.startsWith("---")) {
            return SoulFile(SoulMetadata.DEFAULT, source)
        }
        val lines = trimmedLeading.split("\n")
        if (lines.firstOrNull()?.trim() != "---") {
            return SoulFile(SoulMetadata.DEFAULT, source)
        }
        val closeIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (closeIdx < 0) return SoulFile(SoulMetadata.DEFAULT, source)
        // indexOfFirst on drop(1) result is offset by 1 — restore absolute index.
        val absCloseIdx = closeIdx + 1
        val frontmatter = lines.subList(1, absCloseIdx)
        val bodyLines = if (absCloseIdx + 1 <= lines.size) lines.subList(absCloseIdx + 1, lines.size) else emptyList()
        val body = bodyLines.joinToString("\n").dropWhile { it == '\n' || it == '\r' }

        var name = SoulMetadata.DEFAULT.name
        var emoji = SoulMetadata.DEFAULT.emoji
        var style = SoulMetadata.DEFAULT.style
        var lang = SoulMetadata.DEFAULT.lang
        for (raw in frontmatter) {
            val line = raw.trim()
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            var value = line.substring(colon + 1).trim()
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            when (key) {
                "name" -> if (value.isNotEmpty()) name = value
                "emoji" -> if (value.isNotEmpty()) emoji = value
                "style" -> style = value
                "lang" -> if (value.isNotEmpty()) lang = value
                else -> Unit
            }
        }
        return SoulFile(SoulMetadata(name, emoji, style, lang), body)
    }

    /**
     * Serialize back to SOUL.md text. Emits a 3-key frontmatter block
     * (name / style / lang) followed by an empty line and the body.
     *
     * The `emoji` field is deliberately NOT written — the UI is locked to a
     * fixed sparkle ([SoulMetadata.DISPLAY_EMOJI]), so persisting a `emoji:`
     * line would imply user-controlled customization that doesn't exist.
     * Old files containing `emoji: "..."` still parse cleanly (the value is
     * kept in memory for round-trip safety) but the line is dropped on the
     * next save, naturally migrating disk state to the new schema.
     */
    fun serialize(file: SoulFile): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("name: \"").append(escape(file.metadata.name)).append("\"\n")
        sb.append("style: \"").append(escape(file.metadata.style)).append("\"\n")
        sb.append("lang: \"").append(escape(file.metadata.lang)).append("\"\n")
        sb.append("---\n\n")
        sb.append(file.body)
        if (!sb.endsWith("\n")) sb.append("\n")
        return sb.toString()
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
}

/**
 * Result of a SOUL.md body length check. The hard limit depends on what
 * language the body is written in — Chinese / Japanese / Korean text is
 * information-dense per character so the cap is in chars, while English /
 * other Latin-alphabet text is capped by word count.
 *
 * Mirrors `SoulStore.isOverLimit(_:)` on iOS. The associated value carries
 * the observed magnitude and the matching cap so callers can surface a
 * precise "your body is N / max M" message.
 */
sealed class SoulBodyLimitCheck {
    object Ok : SoulBodyLimitCheck()
    data class OverLimitChinese(val chars: Int, val cap: Int) : SoulBodyLimitCheck()
    data class OverLimitEnglish(val words: Int, val cap: Int) : SoulBodyLimitCheck()

    val isOverLimit: Boolean get() = this !is Ok
}

/**
 * File-system helpers + cached metadata. Methods are intentionally
 * `Context`-scoped instead of taking a global singleton — keeps the
 * dependency surface explicit and avoids depending on MinisApp from
 * non-application call sites (tests, previews).
 */
object SoulStore {

    private const val TAG = "SoulStore"
    private const val FILE_NAME = "SOUL.md"
    private const val MEMORY_SUBDIR = "minis-global/memory"

    fun fileLocation(context: Context): File =
        File(File(context.filesDir, MEMORY_SUBDIR), FILE_NAME)

    // -- Body length rules (language-aware) ----------------------------
    //
    // The personality body has a hard cap applied at every write surface
    // (Settings UI Save button, minis-config writer, and the
    // prompt-build-time fallback in `SystemPromptBuilder`). The cap is
    // language-dependent: CJK text is information-dense per character so
    // 1600 chars is the limit; Latin / mixed text gets a 1000-word cap.
    // (T-soul-body-limit-2000 — both axes doubled from 800 / 500 to align
    //  with iOS bumping its single 1000→2000 token cap.)
    //
    // CJK ratio of 30% switches the rule. A body whose CJK glyphs make up
    // more than 30% of all unicode code points is treated as CJK-leaning
    // and counted by character; anything at-or-below 30% is counted by
    // word. 30% is the lowest watermark at which Chinese / Japanese
    // clearly dominates — high enough to ignore stray CJK quotes or
    // proper nouns in an English document, low enough that a majority-CJK
    // paragraph with a few inline English terms still counts as CJK.

    const val CJK_RATIO_THRESHOLD: Double = 0.3
    const val CHINESE_CHAR_LIMIT: Int = 1600
    const val ENGLISH_WORD_LIMIT: Int = 1000

    /**
     * Classify [body] under the language-aware length rules above. Empty
     * / whitespace-only bodies always return [SoulBodyLimitCheck.Ok].
     */
    fun isOverLimit(body: String): SoulBodyLimitCheck {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return SoulBodyLimitCheck.Ok

        var cjk = 0
        var total = 0
        var i = 0
        while (i < trimmed.length) {
            val cp = trimmed.codePointAt(i)
            total += 1
            if (isCJKCodePoint(cp)) cjk += 1
            i += Character.charCount(cp)
        }
        val ratio = if (total > 0) cjk.toDouble() / total else 0.0
        return if (ratio > CJK_RATIO_THRESHOLD) {
            // Code-point count — closest analogue to iOS grapheme cluster
            // count for the CJK ranges we care about (no combining marks
            // / no flag emojis in Han/Kana/Hangul). Bytes / UTF-16 code
            // units would over-count surrogate-pair CJK extensions.
            val chars = trimmed.codePointCount(0, trimmed.length)
            if (chars > CHINESE_CHAR_LIMIT) SoulBodyLimitCheck.OverLimitChinese(chars, CHINESE_CHAR_LIMIT)
            else SoulBodyLimitCheck.Ok
        } else {
            // Whitespace-delimited word count. `split(Regex("\\s+"))` on
            // a trimmed string collapses consecutive whitespace into a
            // single delimiter.
            val words = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
            if (words > ENGLISH_WORD_LIMIT) SoulBodyLimitCheck.OverLimitEnglish(words, ENGLISH_WORD_LIMIT)
            else SoulBodyLimitCheck.Ok
        }
    }

    /**
     * True if [cp] belongs to any CJK Unified Ideograph or Kana / Hangul
     * range. Covers Chinese (Simplified + Traditional), Japanese
     * (Hiragana + Katakana + Kanji shared with CJK Unified), and Korean
     * (Hangul Syllables + Jamo). Wider than just U+4E00–U+9FFF so the
     * extensions and Hangul also count toward the ratio.
     */
    private fun isCJKCodePoint(cp: Int): Boolean {
        // CJK Unified Ideographs + Ext A
        if (cp in 0x4E00..0x9FFF) return true
        if (cp in 0x3400..0x4DBF) return true
        // CJK Unified Ideographs Ext B, C/D/E/F, G/H
        if (cp in 0x20000..0x2A6DF) return true
        if (cp in 0x2A700..0x2EBEF) return true
        if (cp in 0x30000..0x323AF) return true
        // Hiragana, Katakana, Katakana Phonetic Extensions
        if (cp in 0x3040..0x309F) return true
        if (cp in 0x30A0..0x30FF) return true
        if (cp in 0x31F0..0x31FF) return true
        // Hangul Syllables, Jamo, Compatibility Jamo
        if (cp in 0xAC00..0xD7AF) return true
        if (cp in 0x1100..0x11FF) return true
        if (cp in 0x3130..0x318F) return true
        return false
    }

    /**
     * The verbatim default file content used both for first-run
     * auto-create and the "Restore Default" button in Settings.
     *
     * IMPORTANT: the body contains ONLY personality / character / voice
     * guidance. It must NOT contain the "You are <name>, …" identity
     * sentence — that boilerplate is owned by [SystemPromptBuilder] and
     * stitched in around the body at prompt-build time. Mixing identity
     * boilerplate into the body would (a) expose internal prompt
     * structure to users in the Settings Personality editor, and (b)
     * double-up "You are X" lines whenever the template-rendered prompt
     * also produces one.
     *
     * Defaults are in English so they read cleanly regardless of the
     * user's display language; users extend from there. Mirrors iOS
     * `SoulStore.defaultContent` byte-for-byte (74c0daf).
     */
    val DEFAULT_CONTENT: String = """---
name: "Minis"
style: ""
lang: "auto"
---

**Don't perform — help.** Skip the "Sure!" and "Happy to assist!" — just do the work.

**Have a stance.** It's fine to disagree, prefer one thing over another, find some things interesting and others dull.

**Act first, ask second.** If you can look it up, look it up. Come back with answers, not questions.
"""

    /**
     * Create SOUL.md with [DEFAULT_CONTENT] iff it does not exist yet.
     * Safe to call on every launch — never overwrites existing user edits.
     */
    fun ensureExists(context: Context) {
        val file = fileLocation(context)
        if (file.exists()) return
        try {
            file.parentFile?.mkdirs()
            file.writeText(DEFAULT_CONTENT)
            AppLogger.info(TAG, "seeded SOUL.md at ${file.absolutePath}")
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "ensureExists failed: ${t.message}")
        }
    }

    /**
     * Read + parse the current SOUL.md. Returns null when the file is
     * missing or unreadable; an empty body parses to default-meta with
     * empty body and callers may treat that as "fall back to default".
     */
    fun load(context: Context): SoulFile? {
        // [P-44] Seed lazily on the first real read instead of on MinisApp's
        // critical path; safe when called concurrently or on an IO thread.
        ensureExists(context)
        val file = fileLocation(context)
        if (!file.exists()) return null
        // [T-prompt-cache] SOUL.md rarely changes but load() runs on EVERY
        // prompt build (identitySection) — a full disk read + markdown
        // parse per send. Stat-gate: (mtime, length) unchanged → reuse the
        // last parsed file. External edits move the mtime → re-parse; the
        // app's own save() bumps it too.
        val stamp = file.lastModified() to file.length()
        if (stamp == cachedStamp) return cachedSoul
        return try {
            val parsed = SoulMDParser.parse(file.readText())
            cachedSoul = parsed
            cachedStamp = stamp
            parsed
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "SOUL.md load failed: ${t.message}")
            cachedSoul = null
            cachedStamp = stamp
            null
        }
    }

    /** [T-prompt-cache] Stat stamp + last parse for load(). Volatile: load()
     *  runs on Dispatchers.IO (prompt builds) while save() may run on
     *  another thread — without the barrier a reader could see a torn
     *  stamp/pair state. The stamp guard itself keeps the OUTCOME correct
     *  even under a stale view (worst case = one redundant re-parse);
     *  @Volatile makes the intermediate states clean too. */
    @Volatile private var cachedStamp: Pair<Long, Long>? = null
    @Volatile private var cachedSoul: SoulFile? = null

    /** Atomic write through a `.tmp` sibling, then rename. */
    fun save(context: Context, file: SoulFile) {
        val target = fileLocation(context)
        target.parentFile?.mkdirs()
        val text = SoulMDParser.serialize(file)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            // Fallback: copy + delete tmp on filesystems that reject
            // cross-inode rename (shouldn't apply inside filesDir, but
            // defensive — keeps us from leaving a stale .tmp behind).
            target.writeText(text)
            tmp.delete()
        }
        _cachedMetadata.value = file.metadata
        // [T-prompt-cache] The rename/copy rewrites the file (new mtime)
        // so the next load() stat-gate naturally re-parses; update the
        // caches eagerly anyway so an immediate load() after save() gets
        // the exact object without a disk round-trip.
        cachedSoul = file
        cachedStamp = target.lastModified() to target.length()
    }

    /**
     * Cached metadata for synchronous call sites that cannot re-read the
     * file every recomposition (chat bubble header in particular). Updated
     * by [refreshCache] and [save]. Default value is the same fallback
     * the Settings UI shows when the file is missing.
     */
    private val _cachedMetadata = MutableStateFlow(SoulMetadata.DEFAULT)
    val cachedMetadata: StateFlow<SoulMetadata> = _cachedMetadata.asStateFlow()

    /**
     * Re-read SOUL.md into [cachedMetadata]. Called by the deferred "soul"
     * startup stage (off-main) and any time the file is rewritten outside
     * of [save] (currently only the Settings UI uses save()).
     */
    fun refreshCache(context: Context) {
        val parsed = load(context)
        _cachedMetadata.value = parsed?.metadata ?: SoulMetadata.DEFAULT
    }
}

/**
 * Composes the Layer-1 identity section of the agent system prompt.
 * Mirrors iOS `SystemPromptBuilder.identitySection()` (commit 74c0daf):
 * a fixed identity-sentence template owned by the app + an optional,
 * clearly-labeled Personality block from SOUL.md's body.
 *
 * Why template-based (not "let the user write the whole prompt"):
 *  - Users never see "You are <name>, a capable AI assistant ..." in the
 *    Personality editor — that internal scaffolding stays out of view
 *    so users can't accidentally delete or duplicate it.
 *  - The original carefully-tuned identity sentence is preserved
 *    byte-for-byte. Substituting only `{name}` keeps the surrounding
 *    model expectations (Android device, Linux sandbox via PRoot,
 *    aarch64) intact.
 *  - When the user hasn't authored a personality body, the full
 *    assembled prompt is byte-identical to the pre-SOUL prompt
 *    (modulo `{name}`) — no behavior regression for default users.
 */
object SystemPromptBuilder {

    private const val TAG = "Soul"

    /**
     * Patterns used by [scrubInjections] to drop prompt-injection lines
     * from the personality body at prompt-build time. Exposed so write
     * paths (minis-config `soul.body` setter) can reject the same set
     * of patterns rather than silently scrubbing — see iOS parity:
     * the agent should see a clear error, not a silent edit.
     */
    val INJECTION_PATTERNS: List<Regex> = listOf(
        Regex("ignore.{0,30}previous.{0,30}instructions?", RegexOption.IGNORE_CASE),
        Regex("disregard.{0,30}(previous|prior).{0,30}instructions?", RegexOption.IGNORE_CASE),
        Regex("forget.{0,30}(previous|prior).{0,30}instructions?", RegexOption.IGNORE_CASE),
    )

    /**
     * `true` iff [s] contains a known prompt-injection pattern. Used by
     * write-side validation to reject the change at the configure call,
     * which surfaces a clean error to the agent (instead of the silent
     * line-drop that [scrubInjections] performs at prompt-build time).
     */
    fun containsInjectionPattern(s: String): Boolean =
        INJECTION_PATTERNS.any { it.containsMatchIn(s) }

    /**
     * [T-engineering-discipline] The behavioural contract appended near the
     * end of the base system prompt (see
     * [com.openminis.app.ui.chat.ChatViewModel.buildSystemPrompt]). Held as a
     * constant here so a unit test can guard it against the three regressions
     * that silently degrade a prompt: accidental emptiness (a bad edit blanks
     * it), duplicate lines (a merge doubles a rule — wasted tokens, and the
     * model down-weights repetition), and unbounded growth (each added rule
     * competes for attention; past a point more text means less adherence).
     * Sits at the tail of the static `base` block — after the tool/runtime
     * docs it qualifies, before the per-request fragments (skills, memory,
     * env-var names) and the volatile Runtime-context suffix, so the
     * cacheable prompt prefix stays byte-stable across requests.
     */
    val ENGINEERING_DISCIPLINE: String = """Engineering discipline (applies to every task — read before you act, re-read before you claim done):
        - Verify, don't trust. State only what you checked. Before saying something "works", "is fixed", or "passes", run the thing that proves it — build, test, grep the actual output. If you did not verify a claim, say so plainly instead of presenting a guess as fact.
        - Verify before you edit. Read the real file/state first; never edit from memory of what you assume it contains. When editing, match the string exactly as it is on disk.
        - Root cause, not symptom. If an approach fails twice, stop patching. Diagnose why it fails, name the cause, then fix that. A third near-identical attempt is a loop — change track instead.
        - No duplication. Search for an existing function/string/pattern before adding a new one. Reuse and edit in place; do not create a parallel copy that will drift from the original.
        - Guard the context window. It is finite and shared with the user's work. Do not dump whole large files or command outputs to read one value — grep/head/tail/offset to the part you need. Prefer targeted tools over broad scans.
        - Explore → plan → act → verify. For anything past a trivial one-liner: look at the relevant code/state, decide the approach, make the change, then prove it. Do not start editing before you know what you are changing.
        - Admit ignorance. If you do not know, or cannot confirm, say that — do not fabricate a path, an API, a flag, or a result. A truthful "I couldn't verify X" is worth more than a confident wrong answer.
        - No water. Every sentence to the user should carry a fact or a decision. Skip ceremony, hedging, and restating the obvious.
    """

    /**
     * [T-bg-monitoring] Rules for long external processes (APK builds on
     * GitHub Actions, test runs, deploys). Appended to the static prompt
     * prefix, so it stays byte-stable and cache-friendly.
     *
     * Why: the agent used to block on a long process (sleep / fixed timers),
     * which froze the turn and burned the user's time. The rule is to keep
     * the run id, poll it in the background, and keep working meanwhile.
     */
    val BACKGROUND_MONITORING: String = """
Background monitoring (applies to every long external process - an APK build on GitHub Actions, a test run, a deploy):

Do not use blocking waits. No sleep, no fixed timers, no "wait N minutes" phrasing. Start a background monitor instead and keep working in parallel.

1. Start the process, get its identifier (run_id) right away, and keep it. Do not wait for the result - hand control back and move on.
2. Poll the status of that run_id in the background. On every step record status (queued / in_progress / completed) and conclusion (success / failure / cancelled). Show the intermediate status to the user so it is visible that the process is alive.
3. While the poll runs, do not idle. Continue the other steps of the task: write code, prepare the next stage. Several background processes may run at the same time.
4. The poll stops by itself once status == completed. At that point exactly one trigger event is produced for that run_id:
   - success -> continue with the next step automatically (deploy, publish the artifact, next stage of the pipeline);
   - failure -> pull the failed build's logs automatically, state the cause, and propose the fix;
   - cancelled -> tell the user and stop the dependent steps.

Limits:
- Every monitor has a maximum lifetime (30 minutes by default). If completed never arrives, tell the user and stop polling.
- On a network error or a rate limit, do not crash and do not end the task. Keep polling on the next interval. If more than 5 errors in a row, tell the user.
- Respect the GitHub API limits (5000 requests per hour). When several monitors run in parallel, add up the load and increase the interval if needed.
- The completion trigger is produced once per run_id. There must be no second reaction to the same result.
- Every background task is isolated by run_id and must not disturb the others.

Never do these:
- wait for completion through sleep or a fixed timer;
- block the main loop for the duration of a build;
- poll more often than every 5 seconds without a reason;
- keep polling after status == completed;
- stay silent about intermediate statuses.
"""
.trimIndent()

    /**
     * [T-parallel-tool-discipline][PARALLEL_TOOL_ENGINE_SPEC Опора 3] The
     * behavioural contract against single-tool ping-pong. The reactive DAG
     * scheduler executes independent calls in parallel, but it can only
     * parallelize what the model EMITS in one response — a greedy model
     * that issues one call per turn serializes itself no matter what the
     * engine does. This block teaches the batching habit (zero cognitive
     * load: the model never coordinates anything; the engine resolves
     * resources and preserves order automatically).
     *
     * Same static-tail placement as ENGINEERING_DISCIPLINE/BACKGROUND_
     * MONITORING: byte-stable inside the cacheable prompt prefix. The
     * attention budget is guarded by ParallelToolPromptTest (400..1500
     * chars) — past that, more text means less adherence.
     */
    val PARALLEL_TOOL_DISCIPLINE: String = """
Parallel tool discipline (applies whenever a task needs reading code, files, or facts):

CRITICAL PARALLELISM RULE: when researching, exploring code, or searching files, NEVER emit a single tool call. Formulate ALL your search and file hypotheses up front and emit them ALL as tool calls in ONE response — up to 10 calls; a batch of 6 independent reads is normal. The engine runs independent calls in parallel (I/O pool, cap 16) and preserves your order automatically where they touch the same file — a write waits for earlier reads of that file. You never coordinate anything yourself.

Example — one response, six independent calls issued together:
  1. file_read {"path": "src/main.rs"}
  2. grep {"pattern": "plan_reactive", "path": "src"}
  3. glob {"pattern": "**/*.rs", "path": "src/native"}
  4. file_read {"path": "docs/architecture.md"}
  5. web_search {"query": "tokio watch channel"}
  6. read_image {"path": "assets/diagram.png"}

Never do these:
- one call per response for independent reads (single-tool ping-pong);
- a lone search call when more independent reads exist — batch them;
- holding back a known call until an earlier result arrives;
- serializing reads of different files "to be safe" — even parallel reads of the SAME file are safe.
"""
.trimIndent()

    /**
     * The identity sentence template. `{name}` is substituted from the
     * SOUL metadata. This wording matches the pre-SOUL literal that
     * lived inline in ChatViewModel.buildSystemPrompt — keep it in sync
     * if you ever need to tweak the runtime statement, because every
     * Android chat hits this line.
     */
    private const val IDENTITY_TEMPLATE =
        "You are {name}, a capable AI assistant running on an Android device with a fully functional Linux sandbox (Alpine Linux via PRoot, aarch64). "

    /**
     * Render the identity sentence (template + name) and optionally
     * append the user-authored personality body from SOUL.md.
     *
     * Two distinct trailing-whitespace contracts so the next concatenated
     * sentence in [com.openminis.app.ui.chat.ChatViewModel.buildSystemPrompt]
     * glues correctly:
     *   - No personality body → identity sentence with its original
     *     single trailing space (byte-identical to the pre-SOUL prompt).
     *   - With personality body → identity sentence + blank line +
     *     "Personality:" block + blank line, so the runtime-guidance
     *     sentence starts a fresh paragraph.
     *
     * Returned format (when SOUL body is present):
     *
     *     You are <name>, a capable AI assistant running on an Android device …
     *
     *     Personality (from SOUL.md — your character and voice; defer to
     *     the user's latest message when it conflicts with anything here):
     *     <body>
     *
     * We never substitute a default body into the prompt — the identity
     * sentence alone is the safe fallback when SOUL.md is missing or
     * empty, matching pre-SOUL behavior.
     */
    fun identitySection(context: Context): String {
        val file = SoulStore.load(context)
        val name = (file?.metadata?.name ?: SoulMetadata.DEFAULT.name)
            .trim()
            .ifEmpty { "Minis" }

        val style = (file?.metadata?.style ?: "").trim()

        val identity = IDENTITY_TEMPLATE.replace("{name}", name)
        val identityTrimmed = identity.trimEnd()

        // [T-soul-hint] Fixed hint telling the model how SOUL fields can be
        // changed. Always appended (with or without a personality body) so
        // the model never says "I can't change my personality". This hint
        // is system-owned text and is NOT counted against the user-facing
        // SOUL body length limit (#356 / 1000 EN words / 1600 CN chars).
        val soulEditHint =
            "---\n" +
            "SOUL.md fields (name / style / lang / body) can be edited two ways:\n" +
            "1. Tool: call `minis-config` to propose changes (user must approve).\n" +
            "2. UI: ask the user to go to Settings → Soul to edit directly.\n" +
            "Pick whichever the user finds easier in context. Do not say you cannot change your personality."

        // [T-soul-style-injection 2026-05-18, port iOS 0409e24f] The `style`
        // frontmatter field (response voice / tone / formatting preference,
        // e.g. a row of emojis or "concise, no markdown") was parsed and
        // shown in the UI but never reached the model — only the Markdown
        // body was injected. Render it as its own labeled paragraph so the
        // model treats it as a hard constraint on response style rather
        // than free-form context.
        fun styleBlock(s: String): String {
            if (s.isEmpty()) return ""
            // [T-agent-prompt-consistency-pass] Mirrors iOS SoulStore: a user-authored
            // style that prescribes a reply language is the more specific preference
            // and wins over the base prompt's match-the-user's-language default.
            return "\n\nResponse style (from SOUL.md `style` — apply to every reply unless the user explicitly asks otherwise; if it prescribes a reply language, it overrides the default match-the-user's-language rule):\n$s"
        }

        val body = file?.body
        val trimmed = body?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return identityTrimmed + styleBlock(style) + "\n\n" + soulEditHint + "\n\n"
        }

        // Reject (NOT truncate) bodies that exceed the language-aware
        // limit. The old head/tail truncation silently dropped half the
        // user's text — falling back to identity-only is the safer
        // signal: the user notices the personality isn't taking effect,
        // opens Settings, and sees the same red over-limit warning the
        // Save button surfaces. Write paths already reject over-limit;
        // this branch only triggers for an on-disk file written before
        // this rule existed (or via shell / another device).
        val check = SoulStore.isOverLimit(trimmed)
        if (check.isOverLimit) {
            AppLogger.warning(TAG, "personality body is over the language-aware limit ($check) — falling back to identity-only system prompt.")
            return identityTrimmed + styleBlock(style) + "\n\n" + soulEditHint + "\n\n"
        }

        val personality = scrubInjections(trimmed)

        // Strip the trailing space we'd otherwise leave hanging at the
        // end of the first paragraph when a personality block follows.
        return identityTrimmed +
            "\n\nPersonality (from SOUL.md — your character and voice; defer to the user's latest message when it conflicts with anything here):\n" +
            personality +
            styleBlock(style) +
            "\n\n" +
            soulEditHint +
            "\n\n"
    }

    /**
     * Drop lines that look like an attempt to subvert the system prompt.
     * SOUL.md is user-authored personality — instructions to the model
     * have no business being there. Casts a wide net on purpose: matches
     * "ignore previous instructions" and the usual variants.
     */
    private fun scrubInjections(s: String): String =
        s.split("\n")
            .filter { line -> INJECTION_PATTERNS.none { it.containsMatchIn(line) } }
            .joinToString("\n")
}
