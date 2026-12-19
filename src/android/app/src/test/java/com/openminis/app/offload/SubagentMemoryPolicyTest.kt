package com.openminis.app.offload

import com.openminis.app.data.TokenEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-021] Optional, capped, measured subagent memory. */
class SubagentMemoryPolicyTest {

    @Test
    fun `no blocks means no section - memory stays optional off`() {
        assertEquals("", SubagentMemoryPolicy.buildSection(emptyList()))
    }

    @Test
    fun `section is compact and measured with the shared token estimator`() {
        val section = SubagentMemoryPolicy.buildSection(
            listOf("Build" to "Gradle JVM only", "Env" to "JDK 21"),
        )
        assertTrue(section.startsWith(SubagentMemoryPolicy.HEADER))
        assertTrue(section.contains("- Build: Gradle JVM only"))
        assertEquals(TokenEstimator.ofText(section), SubagentMemoryPolicy.measureTokens(section))
        assertTrue(SubagentMemoryPolicy.measureTokens(section) > 0)
    }

    @Test
    fun `token cap bounds the section`() {
        val blocks = (1..8).map { i -> "Block-$i" to "value ".repeat(80) }
        val section = SubagentMemoryPolicy.buildSection(blocks, maxTokens = 120)
        assertTrue(SubagentMemoryPolicy.measureTokens(section) <= 120)
        assertTrue(section.contains("memory capped") || section.lines().size < 10)
    }

    @Test
    fun `default cap holds for oversized input`() {
        val blocks = (1..8).map { i -> "L$i" to "x".repeat(SubagentMemoryPolicy.MAX_VALUE_CHARS) }
        val section = SubagentMemoryPolicy.buildSection(blocks)
        assertTrue(SubagentMemoryPolicy.measureTokens(section) <= SubagentMemoryPolicy.DEFAULT_MAX_TOKENS)
    }

    @Test
    fun `at most MAX_BLOCKS lines are emitted`() {
        val blocks = (1..20).map { i -> "L$i" to "v$i" }
        val section = SubagentMemoryPolicy.buildSection(blocks, maxTokens = 10_000)
        val lines = section.lines().drop(1)
        assertEquals(SubagentMemoryPolicy.MAX_BLOCKS, lines.size)
    }

    @Test
    fun `non-positive cap disables injection`() {
        assertEquals("", SubagentMemoryPolicy.buildSection(listOf("a" to "b"), maxTokens = 0))
    }
}
