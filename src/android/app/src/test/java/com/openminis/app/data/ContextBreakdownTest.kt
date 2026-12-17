package com.openminis.app.data

import com.openminis.app.engine.TurnPressure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-14] Breakdown contract:
 *  - the prompt classifier partitions the whole system prompt into
 *    system/memory/skills/MCP/runtime without dropping a character;
 *  - all eight categories sum exactly to the request total (chars and tokens);
 *  - the token total stays equal to the existing aggregate estimator (the
 *    `[Context]` estimate), so the breakdown adds attribution without moving
 *    the number that gates/warnings read;
 *  - the `T = W − reserve − 13K` boundary math is unchanged.
 */
class ContextBreakdownTest {

    private val base = "Base system instructions."
    private val skills = "\n\nSkills:\nReusable instruction sets stored at /var/minis/skills/\n" +
        "<available_skills><skill><name>demo</name></skill></available_skills>"
    private val mcp = "\n\nAvailable MCP Servers (use minis-mcp-cli to discover and call):\n- demo"
    private val memory = "\n\nGlobal memory (GLOBAL.md — read-only, user-maintained). g" +
        "\n\nPinned canon (CANON.md — user-confirmed standing rules and facts). c" +
        "\n\nRelevant memories (keyword-matched to this message):\nr" +
        "\n\nРелевантные долгосрочные воспоминания (supermemory):\n• s" +
        "\n\nRecent memories (auto-injected from daily logs):\nToday's daily log" +
        "\n\n=== PLAN STATE (snapshot at session open) ===\nplan"
    private val runtime = "\n\nConfigured environment variables (NAMES only — values are secret and NOT shown):\nA" +
        "\n\nRuntime context:\n- Current date: 2026-12-18"
    private val prompt = base + skills + mcp + memory + runtime

    @Test
    fun `prompt classifier partitions the prompt in append order`() {
        val parts = ContextPromptClassifier.classify(prompt)
        assertEquals(prompt.length, parts.totalChars)
        assertEquals(base.length, parts.systemChars)
        assertEquals(skills.length, parts.skillsChars)
        assertEquals(mcp.length, parts.mcpChars)
        assertEquals(memory.length, parts.memoryChars)
        assertEquals(runtime.length, parts.runtimeChars)
    }

    @Test
    fun `prompt without markers stays entirely system`() {
        val plain = "You are Minis, a capable AI assistant."
        val parts = ContextPromptClassifier.classify(plain)
        assertEquals(plain.length, parts.systemChars)
        assertEquals(plain.length, parts.totalChars)
        assertEquals(0, parts.memoryChars + parts.skillsChars + parts.mcpChars + parts.runtimeChars)
    }

    @Test
    fun `all eight categories sum to the request total`() {
        val breakdown = ContextBreakdown.of(
            systemPrompt = prompt,
            toolsChars = 500,
            historyChars = 350,
            attachmentTokens = 85,
        )
        assertEquals(prompt.length, breakdown.promptChars)
        assertEquals(prompt.length + 500 + 350, breakdown.totalChars)
        assertEquals(0, breakdown.attachments.chars)
        assertEquals(85, breakdown.attachments.tokens)
        assertEquals(TokenEstimator.ofChars(350), breakdown.history.tokens)

        val overhead = TokenEstimator.ofChars((prompt.length + 500).toLong()) + 85
        assertEquals(overhead, breakdown.overheadTokens)
        assertEquals(TokenEstimator.ofChars(350) + overhead, breakdown.totalTokens)

        assertEquals(
            breakdown.totalChars,
            ContextCategory.values().sumOf { breakdown[it].chars },
        )
        assertEquals(
            breakdown.totalTokens,
            ContextCategory.values().sumOf { breakdown[it].tokens },
        )
        assertEquals(
            breakdown.totalChars,
            breakdown.system.chars + breakdown.tools.chars + breakdown.history.chars +
                breakdown.memory.chars + breakdown.skills.chars + breakdown.mcp.chars +
                breakdown.runtime.chars + breakdown.attachments.chars,
        )
        assertEquals(
            breakdown.system.chars + breakdown.memory.chars + breakdown.skills.chars +
                breakdown.mcp.chars + breakdown.runtime.chars,
            breakdown.promptChars,
        )
        assertEquals(
            breakdown.system.tokens + breakdown.memory.tokens + breakdown.skills.tokens +
                breakdown.mcp.tokens + breakdown.runtime.tokens,
            breakdown.promptTokens,
        )
        assertEquals(
            breakdown.totalTokens,
            breakdown.system.tokens + breakdown.tools.tokens + breakdown.history.tokens +
                breakdown.memory.tokens + breakdown.skills.tokens + breakdown.mcp.tokens +
                breakdown.runtime.tokens + breakdown.attachments.tokens,
        )
        assertTrue(breakdown.system.tokens > 0)
        assertTrue(breakdown.tools.tokens > 0)
        assertTrue(breakdown.history.tokens > 0)
        assertTrue(breakdown.memory.tokens > 0)
        assertTrue(breakdown.skills.tokens > 0)
        assertTrue(breakdown.mcp.tokens > 0)
        assertTrue(breakdown.runtime.tokens > 0)
        assertTrue(breakdown.attachments.tokens > 0)
    }

    @Test
    fun `empty request has zero breakdown`() {
        val empty = ContextBreakdown.of(null, 0, 0)
        assertEquals(0, empty.totalChars)
        assertEquals(0, empty.totalTokens)
        assertEquals(0, empty.overheadTokens)
        assertEquals(ContextBreakdown.EMPTY, empty)
    }

    @Test
    fun `token allocation is exact even when per-category rounding differs`() {
        // One char in system + the long skills marker: per-category ceil calls
        // would add one extra token; largest-remainder allocation keeps the
        // aggregate total exact.
        val shortPrompt = "a" + skills
        val breakdown = ContextBreakdown.of(shortPrompt, toolsChars = 0, historyChars = 0)
        assertEquals(TokenEstimator.ofChars(shortPrompt.length.toLong()), breakdown.totalTokens)
        assertEquals(
            breakdown.totalTokens,
            breakdown.parts.values.sumOf { it.tokens },
        )
    }

    @Test
    fun `supplied estimator drives both history and overhead totals`() {
        val half = { chars: Long -> ((chars + 1) / 2).toInt() }
        val short = "base\n\nRuntime context:\n- date"
        val breakdown = ContextBreakdown.of(
            systemPrompt = short,
            toolsChars = 10,
            historyChars = 20,
            attachmentTokens = 3,
            estimator = half,
        )
        assertEquals(10, breakdown.history.tokens)
        assertEquals(((short.length + 10 + 1) / 2).toInt() + 3, breakdown.overheadTokens)
        assertEquals(10 + breakdown.overheadTokens, breakdown.totalTokens)
    }

    @Test
    fun `context window boundary math is unchanged`() {
        assertEquals(0, ContextWindowBudget.threshold(0))
        assertEquals(0, ContextWindowBudget.threshold(-1))
        assertEquals(30_000, ContextWindowBudget.threshold(64_000))
        assertEquals(166_000, ContextWindowBudget.threshold(200_000))
        assertEquals(0, TurnPressure.thresholdFor(0))
        assertEquals(166_000, TurnPressure.thresholdFor(200_000))
        val policy = ContextPolicy.forContextWindow(200_000)
        assertEquals(ContextPolicy.CheckResult.OK, policy.checkWarning(165_999, 200_000))
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.checkWarning(166_000, 200_000))
    }
}
