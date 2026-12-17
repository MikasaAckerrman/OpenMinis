package com.openminis.app.data

import com.openminis.app.engine.EngineMessage
import com.openminis.app.engine.EngineRole
import com.openminis.app.engine.EngineToolCall
import com.openminis.app.engine.TurnPressure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

/**
 * [P-14] Estimator contract and parity fixtures.
 *
 * There are two deliberately separate estimators:
 *  - [TokenEstimator] is the ONLY wire/budget/context-pressure estimator:
 *    engine `[Context]`/`[Wire]`/`[Pressure]`, history estimates and the UI
 *    pressure fallback all count chars / 3.5 (ceil);
 *  - [BPETokenizer.countTokens] is the per-part offload/tail-ranking counter
 *    (codepoints / 3, iOS parity) and [BPETokenizer.countImageTokens] is the
 *    shared image-grid counter. It is never used for the context budget.
 *
 * The fixtures below pin that separation: engine and shared char counting
 * agree exactly, while the offload estimator stays inside the documented
 * ~16.7 % band (3.5 vs 3 chars/token) for BMP text. Surrogate-pair text is
 * pinned separately because the offload counter walks codepoints while the
 * wire counter walks UTF-16 chars.
 */
class TokenEstimatorContractTest {

    private val fixtures = listOf(
        "English prose: " + "the quick brown fox jumps over the lazy dog. ".repeat(8),
        "Русский текст: " + "контекст и токены должны считаться одинаково. ".repeat(8),
        "JSON: " + """{"path":"/var/minis/workspace/report.md","content":"line\n"}""".repeat(5),
        "中文测试: " + "上下文预算估算测试".repeat(12),
    )

    @Test
    fun `wire estimator is the single engine and shared-char path on fixtures`() {
        for (text in fixtures) {
            val wire = TokenEstimator.ofText(text)
            val engine = TurnPressure.estimateTokens(
                listOf(EngineMessage(EngineRole.USER, text = text)),
            )
            val expected = ceil(text.length / TokenEstimator.CHARS_PER_TOKEN).toInt()
            assertEquals(wire, expected)
            assertEquals(wire, engine)
        }
    }

    @Test
    fun `offload estimator stays in the documented band and is explicitly separate`() {
        for (text in fixtures) {
            val wire = TokenEstimator.ofText(text)
            val offload = BPETokenizer.countTokens(text)
            assertTrue("offload=$offload wire=$wire", offload >= wire)
            assertTrue(
                "offload=$offload wire=$wire",
                offload.toLong() * 100L <= wire.toLong() * 125L,
            )
        }
    }

    @Test
    fun `engine history estimate sums every wire category through TokenEstimator`() {
        val args = """{"path":"/a"}"""
        val history = listOf(
            EngineMessage(EngineRole.USER, text = "do it"),
            EngineMessage(
                EngineRole.ASSISTANT,
                text = "answer",
                reasoningContent = "think",
                toolCalls = listOf(EngineToolCall("c1", "file_read", args)),
            ),
            EngineMessage(EngineRole.TOOL, text = "result", toolCallId = "c1"),
        )
        val totalChars = 5 + 6 + 5 + args.length + 6
        assertEquals(
            TokenEstimator.ofChars(totalChars.toLong()),
            TurnPressure.estimateTokens(history),
        )
    }

    @Test
    fun `surrogate fixtures are pinned as an explicit offload-vs-wire difference`() {
        val emoji = "😀".repeat(30)
        assertEquals(18, TokenEstimator.ofText(emoji))
        assertEquals(10, BPETokenizer.countTokens(emoji))
        assertTrue(BPETokenizer.countTokens(emoji) < TokenEstimator.ofText(emoji))
    }
}
