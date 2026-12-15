package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P1-context-live-diet] The pure view: last five result groups verbatim,
 * older fat bodies stubbed, protocol shape untouched.
 */
class ContextLiveDietTest {

    private fun group(
        i: Int,
        chars: Int = 8_000,
        tool: String = "file_read",
        args: String = """{"path":"/tmp/f$i.txt"}""",
        failed: Boolean = false,
    ): List<EngineMessage> = listOf(
        EngineMessage(
            role = EngineRole.ASSISTANT,
            text = "round $i",
            toolCalls = listOf(EngineToolCall("c$i", tool, args)),
            reasoningContent = "reasoning-$i",
        ),
        EngineMessage(
            role = EngineRole.TOOL,
            text = "x".repeat(chars),
            toolCallId = "c$i",
            toolName = tool,
            toolFailed = failed,
        ),
    )

    private fun history(
        groups: Int,
        chars: Int = 8_000,
        failed: Set<Int> = emptySet(),
    ): List<EngineMessage> = buildList {
        add(EngineMessage(EngineRole.USER, text = "go"))
        for (i in 1..groups) addAll(group(i, chars, failed = i in failed))
    }

    private fun toolMsg(messages: List<EngineMessage>, id: String): EngineMessage =
        messages.first { it.role == EngineRole.TOOL && it.toolCallId == id }

    @Test
    fun `keeps the five newest groups verbatim and clears older fat results`() {
        val input = history(7)
        val view = ContextLiveDiet.view(input)

        assertEquals(7, view.groupsTotal)
        assertEquals(5, view.groupsKept)
        assertEquals(2, view.cleared)
        assertEquals(input.size, view.messages.size)

        // Groups 1-2 are older than the five-group window: stubbed.
        val stub = toolMsg(view.messages, "c1").text
        assertTrue(stub.startsWith(ContextLiveDiet.MARKER_PREFIX))
        assertTrue(stub.contains("8000 chars"))
        assertTrue(stub.contains("re-read /tmp/f1.txt"))

        // The five newest groups ride verbatim.
        assertEquals(8_000, toolMsg(view.messages, "c3").text.length)
        assertEquals(8_000, toolMsg(view.messages, "c5").text.length)
        assertEquals(8_000, toolMsg(view.messages, "c7").text.length)
        // [review-minor] keptOld counts OLD results left verbatim, not the
        // fresh tail: both old groups here were cleared.
        assertEquals(0, view.keptOld)
    }

    @Test
    fun `keeps every id, role and position`() {
        val input = history(7)
        val view = ContextLiveDiet.view(input)

        assertEquals(input.map { it.role }, view.messages.map { it.role })
        assertEquals(
            input.filter { it.role == EngineRole.TOOL }.map { it.toolCallId },
            view.messages.filter { it.role == EngineRole.TOOL }.map { it.toolCallId },
        )
        // The assistant round (tool_use side of the pairing) is the same object.
        assertSame(input[1], view.messages[1])
    }

    @Test
    fun `never clears a failed tool result`() {
        val input = history(7, failed = setOf(1, 2))
        val view = ContextLiveDiet.view(input)

        assertEquals(0, view.cleared)
        assertEquals(8_000, toolMsg(view.messages, "c1").text.length)
        assertEquals(8_000, toolMsg(view.messages, "c2").text.length)
    }

    @Test
    fun `leaves small old results alone`() {
        val input = history(7, chars = 1_200)
        val view = ContextLiveDiet.view(input)
        assertEquals(0, view.cleared)
        assertEquals(1_200, toolMsg(view.messages, "c1").text.length)
        // Only the two OLD groups' results count; the fresh five do not.
        assertEquals(2, view.keptOld)
    }

    @Test
    fun `exactly five groups means nothing is old`() {
        val view = ContextLiveDiet.view(history(5))
        assertEquals(0, view.cleared)
        assertEquals(5, view.groupsKept)
        assertEquals(8_000, toolMsg(view.messages, "c1").text.length)
    }

    @Test
    fun `does not mutate the input list or its messages`() {
        val input = history(7)
        val original = toolMsg(input, "c1").text
        ContextLiveDiet.view(input)
        assertEquals(original, toolMsg(input, "c1").text)
        assertEquals(8_000, original.length)
    }

    @Test
    fun `a second pass over its own view clears nothing`() {
        val first = ContextLiveDiet.view(history(7))
        val second = ContextLiveDiet.view(first.messages)
        assertEquals(0, second.cleared)
        assertEquals(
            first.messages.filter { it.role == EngineRole.TOOL }.map { it.text },
            second.messages.filter { it.role == EngineRole.TOOL }.map { it.text },
        )
    }

    @Test
    fun `a result without a path says re-run the tool`() {
        val input = buildList {
            add(EngineMessage(EngineRole.USER, text = "go"))
            addAll(group(1, tool = "shell_execute", args = """{"command":"ls"}"""))
            for (i in 2..7) addAll(group(i))
        }
        val stub = toolMsg(ContextLiveDiet.view(input).messages, "c1").text
        // [review-minor] A shell command may be destructive; never invite a
        // blind re-run.
        assertTrue(stub.contains("re-run only if idempotent"))
    }

    @Test
    fun `assistant reasoning is untouched`() {
        val view = ContextLiveDiet.view(history(7))
        val assistant = view.messages.first {
            it.role == EngineRole.ASSISTANT && it.toolCalls.any { call -> call.id == "c1" }
        }
        assertEquals("reasoning-1", assistant.reasoningContent)
        assertEquals("round 1", assistant.text)
    }

    @Test
    fun `counters describe the saving`() {
        val view = ContextLiveDiet.view(history(7))
        assertEquals(7 * 8_000, view.resultCharsBefore)
        assertEquals(view.resultCharsBefore - view.charsSaved, view.resultCharsAfter)
        assertTrue(view.charsSaved > 15_000)
    }

    @Test
    fun `empty history yields an empty view`() {
        val view = ContextLiveDiet.view(emptyList())
        assertEquals(0, view.messages.size)
        assertEquals(0, view.cleared)
        assertEquals(0, view.groupsTotal)
    }
}
