@file:Suppress("MagicNumber")

package com.openminis.app.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-54] Skill tool contract: input validation, wrapper output, errors/suggestions. */
class SkillToolTest {

    private class FakePort(
        var outcome: SkillLoadOutcome,
        var loader: (SkillMetadata, Int) -> SkillContent? = { metadata, _ ->
            SkillContent(
                metadata = metadata,
                content = "# Demo Skill\n\nFollow this workflow.",
                baseDirectory = metadata.directory,
                bytesRead = 37,
                sizeBytes = 37,
                truncated = false,
            )
        },
    ) : SkillCatalogPort {
        var flushes = 0

        override fun currentCatalog(): SkillLoadOutcome = outcome

        override suspend fun flush(): SkillLoadOutcome {
            flushes++
            return outcome
        }

        override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
            val metadata = SkillCatalogMatcher.find(outcome.skills, name)
                ?: throw SkillNotFoundError(name)
            return loader(metadata, maxBytes) ?: throw SkillNotFoundError(name)
        }
    }

    private fun skill(
        name: String = "demo-skill",
        qualifiedName: String? = null,
    ): SkillMetadata = SkillMetadata(
        name = name,
        id = name,
        description = "Use this for demo workflows",
        qualifiedName = qualifiedName,
        path = "/workspace/.zcode/skills/$name/SKILL.md",
        directory = "/workspace/.zcode/skills/$name",
        rootPath = "/workspace/.zcode/skills",
        hostPath = "/host/workspace/.zcode/skills/$name/SKILL.md",
        hostDirectory = "/host/workspace/.zcode/skills/$name",
        scope = SkillScope.PROJECT,
        source = SkillSource.ZCODE,
    )

    private fun outcome(vararg skills: SkillMetadata): SkillLoadOutcome =
        SkillLoadOutcome(skills.toList(), emptyList(), skills.size)

    @Test
    fun `golden output wraps body with base directory and reports loaded metadata`() = runBlocking {
        val metadata = skill()
        val port = FakePort(outcome(metadata))
        val loaded = ArrayList<SkillMetadata>()
        val result = SkillToolEngine.execute(
            """{"skill":"demo-skill","args":"ignored"}""",
            port,
            onLoaded = { loaded.add(it) },
        )
        assertTrue(result.success)
        assertEquals(1, loaded.size)
        assertEquals(metadata, loaded.single())
        assertEquals(
            "<skill_content name=\"demo-skill\">\n" +
                "# Skill: demo-skill\n" +
                "# Demo Skill\n\nFollow this workflow.\n" +
                "Base directory for this skill: /workspace/.zcode/skills/demo-skill\n" +
                "Relative paths in this skill are relative to this base directory.\n" +
                "</skill_content>",
            result.output,
        )
    }

    @Test
    fun `legacy name expands skill dir variables and marks truncation`() = runBlocking {
        val metadata = skill()
        val body = "Read \${CLAUDE_SKILL_DIR}/references.md and \${ZCODE_SKILL_DIR}/notes.md."
        val port = FakePort(outcome(metadata)) { loaded, _ ->
            SkillContent(
                metadata = loaded,
                content = body,
                baseDirectory = "/workspace/.zcode/skills/demo-skill",
                bytesRead = 100_000,
                sizeBytes = 120_000,
                truncated = true,
            )
        }
        val result = SkillToolEngine.execute("""{"name":"demo-skill"}""", port)
        assertTrue(result.success)
        assertTrue(result.output.contains("/workspace/.zcode/skills/demo-skill/references.md"))
        assertTrue(result.output.contains("/workspace/.zcode/skills/demo-skill/notes.md"))
        assertTrue(result.output.contains("[Skill content truncated]"))
        assertTrue(result.output.endsWith("</skill_content>"))
    }

    @Test
    fun `invalid inputs return code 1 with invalid format message`() = runBlocking {
        val port = FakePort(outcome(skill()))
        val invalidInputs = listOf(
            "{}",
            """{"skill":"   "}""",
            """{"skill":12}""",
            """{"name":""}""",
            "not-json",
        )
        for (input in invalidInputs) {
            val result = SkillToolEngine.execute(input, port)
            assertFalse(input, result.success)
            assertEquals(input, SkillToolEngine.INVALID_FORMAT_CODE, result.errorCode)
            assertTrue(input, result.output.startsWith("Invalid skill format:"))
        }
        assertEquals(0, port.flushes)
    }

    @Test
    fun `non-string args is rejected while absent or null args remains valid`() = runBlocking {
        val port = FakePort(outcome(skill()))
        val invalid = listOf(
            """{"skill":"demo-skill","args":123}""",
            """{"skill":"demo-skill","args":["x"]}""",
            """{"skill":"demo-skill","args":{"k":"v"}}""",
            """{"skill":"demo-skill","args":true}""",
        )
        for (input in invalid) {
            assertNull(input, SkillToolEngine.parseInput(input))
            val result = SkillToolEngine.execute(input, port)
            assertFalse(input, result.success)
            assertEquals(input, SkillToolEngine.INVALID_FORMAT_CODE, result.errorCode)
            assertEquals(
                input,
                "Invalid skill format: args must be a string",
                result.output,
            )
        }
        assertEquals(0, port.flushes)
        assertTrue(SkillToolEngine.execute("""{"skill":"demo-skill"}""", port).success)
        assertNull(SkillToolEngine.parseInput("""{"skill":"demo-skill","args":null}""")?.args)
        val parsed = SkillToolEngine.parseInput("""{"skill":"demo-skill","args":"x y"}""")
        assertEquals("x y", parsed?.args)
    }

    @Test
    fun `unknown skill returns code 2 with closest suggestion within distance 2`() = runBlocking {
        val port = FakePort(outcome(skill("alpha"), skill("beta")))
        val typo = SkillToolEngine.execute("""{"skill":"alph"}""", port)
        assertFalse(typo.success)
        assertEquals(SkillToolEngine.UNKNOWN_SKILL_CODE, typo.errorCode)
        assertEquals("Unknown skill: alph. Did you mean alpha?", typo.output)

        val unrelated = SkillToolEngine.execute("""{"skill":"zzzzzz"}""", port)
        assertEquals("Unknown skill: zzzzzz", unrelated.output)
        assertEquals(SkillToolEngine.UNKNOWN_SKILL_CODE, unrelated.errorCode)

        val qualifiedPort = FakePort(outcome(skill("pptx", qualifiedName = "docs:pptx")))
        val qualified = SkillToolEngine.execute("""{"skill":"docs:ppt"}""", qualifiedPort)
        assertEquals("Unknown skill: docs:ppt. Did you mean docs:pptx?", qualified.output)
    }

    @Test
    fun `generic load failure returns code 3 and skips onLoaded`() = runBlocking {
        val metadata = skill()
        val port = FakePort(outcome(metadata)) { _, _ -> throw IllegalStateException("boom") }
        val loaded = ArrayList<SkillMetadata>()
        val result = SkillToolEngine.execute(
            """{"skill":"demo-skill"}""",
            port,
            onLoaded = { loaded.add(it) },
        )
        assertFalse(result.success)
        assertEquals(SkillToolEngine.LOAD_FAILED_CODE, result.errorCode)
        assertEquals("Skill load failed: boom", result.output)
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun `levenshtein distance handles edits`() {
        assertEquals(0, SkillToolEngine.levenshteinDistance("same", "same"))
        assertEquals(1, SkillToolEngine.levenshteinDistance("alph", "alpha"))
        assertEquals(3, SkillToolEngine.levenshteinDistance("kitten", "sitting"))
        assertEquals(3, SkillToolEngine.levenshteinDistance("", "abc"))
    }
}
