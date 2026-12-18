package com.openminis.app.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-16] Deterministic prompt-fragment order + caps for skills and MCP.
 *
 * F-A2-04 was confirmed by the pre-fix prefix-hash probe: with >20 skills,
 * reading one omitted skill (recordSkillUse, useCount 0 -> 1) changed the
 * skills fragment hash, moved the omitted skill into the top-20 and changed
 * the full system prompt hash. These tests pin the fixed contract: same
 * inputs -> byte-identical fragment; useCount no longer influences the order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PromptFragmentOrderTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun skillNames(fragment: String): List<String> =
        Regex("<name>([^<]+)</name>").findAll(fragment).map { it.groupValues[1] }.toList()

    @Test
    fun `skills fragment is deterministic and useCount does not change it`() {
        val repo = SkillRepository(context)
        val tag = "p16skill${System.nanoTime()}"
        val session = "$tag-session"
        // Isolate this test from any skills other tests/initialization left behind.
        repo.skills.value.forEach { repo.setSessionOverride(session, it.id, false) }
        for (i in 1..25) {
            repo.add(name = "$tag-$i", description = "d".repeat(260), body = "body")
        }

        val first = repo.skillPromptFragment(session)!!
        val second = repo.skillPromptFragment(session)!!
        assertEquals("repeated calls must be byte-identical", first, second)
        assertEquals(sha256(first), sha256(second))

        val names = skillNames(first)
        assertEquals(SkillRepository.MAX_SKILLS_IN_PROMPT, names.size)
        assertEquals("emitted entries must be sorted by id/name", names.sorted(), names)
        assertTrue(
            "fragment must stay within its char cap",
            first.length <= SkillRepository.MAX_SKILL_FRAGMENT_CHARS,
        )
        assertTrue(first.contains("more skills not shown above"))
        assertTrue(first.contains("List /var/minis/skills/"))

        val own = repo.skills.value.filter { it.name.startsWith(tag) }
        val omitted = own.first { it.name !in names }
        repo.recordSkillUse(omitted.id)
        assertEquals(1.0, repo.skills.value.first { it.id == omitted.id }.useCount, 0.0)
        val afterUse = repo.skillPromptFragment(session)!!
        assertEquals("recordSkillUse must not reshuffle the prompt", first, afterUse)
        assertEquals(sha256(first), sha256(afterUse))
        assertEquals(omitted.name !in skillNames(afterUse), true)

        // A fresh repository instance reading the same store returns the same bytes.
        val fresh = SkillRepository(context)
        assertEquals(first, fresh.skillPromptFragment(session))

        assertEquals(10, SkillRepository.MAX_SKILLS_IN_PROMPT)
        assertEquals(4_500, SkillRepository.MAX_SKILL_FRAGMENT_CHARS)
    }

    @Test
    fun `skills fragment stays inside the char cap with many long omitted names`() {
        val repo = SkillRepository(context)
        val tag = "p16long${System.nanoTime()}"
        val session = "$tag-session"
        repo.skills.value.forEach { repo.setSessionOverride(session, it.id, false) }
        for (i in 1..30) {
            val longName = "$tag-$i-" + "n".repeat(70)
            repo.add(name = longName, description = "d".repeat(260), body = "body")
        }
        val fragment = repo.skillPromptFragment(session)!!
        assertTrue(
            "fragment exceeded char cap: ${fragment.length}",
            fragment.length <= SkillRepository.MAX_SKILL_FRAGMENT_CHARS,
        )
        assertTrue(fragment.contains("skill list truncated at 4500 chars"))
        // Pathological names may force the last entry past the ceiling; the
        // fragment stays bounded and never lists more than the count cap.
        assertTrue(skillNames(fragment).size in 1..SkillRepository.MAX_SKILLS_IN_PROMPT)
    }

    @Test
    fun `mcp fragment is deterministic in id order with recent-add selection`() {
        val repo = MCPRepository(context)
        val tag = "p16mcp${System.nanoTime()}"
        val session = "$tag-session"
        repo.servers.value.forEach { repo.setSessionOverride(session, it.id, false) }
        val base = 1_700_000_000_000L
        for (i in 1..15) {
            repo.add(
                MCPRepository.MCPServerConfig(
                    id = "$tag-%02d".format(i),
                    note = "n".repeat(260),
                    url = "http://localhost:1234/mcp",
                    createdAt = base + i,
                ),
            )
        }

        val first = repo.mcpPromptFragment(session)!!
        val second = repo.mcpPromptFragment(session)!!
        assertEquals("repeated calls must be byte-identical", first, second)

        val entries = first.lines().filter { it.startsWith("- $tag-") }
        assertEquals(MCPRepository.MAX_MCPS_IN_PROMPT, entries.size)
        // Top-10 by createdAt desc = 15..06; emitted in id order = 06..15.
        val expectedIds = (6..15).map { "$tag-%02d".format(it) }
        assertEquals(expectedIds, entries.map { it.removePrefix("- ").substringBefore(":") })
        assertTrue(first.length <= MCPRepository.MAX_MCP_FRAGMENT_CHARS)
        assertTrue(first.contains("minis-mcp-cli tools"))

        val fresh = MCPRepository(context)
        assertEquals(first, fresh.mcpPromptFragment(session))

        assertEquals(10, MCPRepository.MAX_MCPS_IN_PROMPT)
        assertEquals(3_000, MCPRepository.MAX_MCP_FRAGMENT_CHARS)
    }

    @Test
    fun `mcp fragment caps long entries and stays under the char ceiling`() {
        val repo = MCPRepository(context)
        val tag = "p16mcplong${System.nanoTime()}"
        val session = "$tag-session"
        repo.servers.value.forEach { repo.setSessionOverride(session, it.id, false) }
        val base = 1_700_000_100_000L
        for (i in 1..12) {
            repo.add(
                MCPRepository.MCPServerConfig(
                    id = "$tag-" + "s".repeat(300) + "-$i",
                    note = "n".repeat(260),
                    url = "http://localhost:1234/mcp",
                    createdAt = base + i,
                ),
            )
        }
        val fragment = repo.mcpPromptFragment(session)!!
        assertTrue(
            "fragment exceeded char cap: ${fragment.length}",
            fragment.length <= MCPRepository.MAX_MCP_FRAGMENT_CHARS,
        )
        assertTrue(fragment.contains("MCP server list truncated at 3000 chars"))
    }
}
