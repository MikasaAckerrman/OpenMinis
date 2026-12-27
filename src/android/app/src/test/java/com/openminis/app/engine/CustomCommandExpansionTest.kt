@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-53] Custom command expansion, argument parsing, shell hand-off and invocation resolve. */
class CustomCommandExpansionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun command(
        body: String,
        name: String = "demo",
        scope: CustomCommandScope = CustomCommandScope.PROJECT,
        source: CustomCommandSource = CustomCommandSource.ZCODE,
        skills: List<String> = emptyList(),
    ): CustomCommandContent {
        val metadata = CustomCommandMetadata(
            name = name,
            description = "Demo command",
            skills = skills,
            path = "/tmp/$name.md",
            rootPath = "/tmp",
            scope = scope,
            source = source,
        )
        return CustomCommandContent(
            metadata = metadata,
            content = body,
            bytesRead = body.length,
            sizeBytes = body.length.toLong(),
            truncated = false,
        )
    }

    @Test
    fun `golden expansion includes header skills preamble and arguments`() {
        val expanded = CustomCommandExpander.expand(
            args = "\"auth flow\" high",
            command = command(
                body = "Review \$ARGUMENTS then run \$1 for \$2.",
                skills = listOf("alpha", "beta"),
            ),
        )
        assertEquals(2, expanded.argumentCount)
        assertTrue(expanded.usedArgumentsPlaceholder)
        assertEquals(
            "Run custom command /demo.\n" +
                "Command source: project/zcode.\n" +
                "Required skills: `alpha`, `beta`.\n" +
                "Before following the command body, call the Skill tool for `alpha`, `beta`.\n" +
                "\n" +
                "Review \"auth flow\" high then run auth flow for high.",
            expanded.prompt,
        )
    }

    @Test
    fun `arguments without placeholders append user arguments block`() {
        val withArgs = CustomCommandExpander.expand("src/auth.ts", command("Review the code."))
        assertFalse(withArgs.usedArgumentsPlaceholder)
        assertEquals(1, withArgs.argumentCount)
        assertEquals(
            "Run custom command /demo.\nCommand source: project/zcode.\n\n" +
                "Review the code.\n\nUser arguments:\nsrc/auth.ts",
            withArgs.prompt,
        )
        val withoutArgs = CustomCommandExpander.expand("", command("Review the code."))
        assertEquals(0, withoutArgs.argumentCount)
        assertFalse(withoutArgs.prompt.contains("User arguments:"))
    }

    @Test
    fun `positional placeholders without arguments become empty and mark placeholder used`() {
        val empty = CustomCommandExpander.expand("", command("A \$1 B \$9"))
        assertTrue(empty.usedArgumentsPlaceholder)
        assertEquals(0, empty.argumentCount)
        assertTrue(empty.prompt.endsWith("\n\nA  B"))

        val zero = CustomCommandExpander.expand("x", command("zero=\$0 end"))
        assertTrue(zero.usedArgumentsPlaceholder)
        assertEquals(1, zero.argumentCount)
        assertTrue(zero.prompt.endsWith("\n\nzero= end"))
    }

    @Test
    fun `split arguments handles quotes escapes and trailing backslash`() {
        assertEquals(
            listOf("one two", "three four"),
            CustomCommandExpander.splitArguments("'one two' three\\ four"),
        )
        assertEquals(
            listOf("a b", "c d"),
            CustomCommandExpander.splitArguments("\"a b\" 'c d'"),
        )
        assertEquals(listOf("x\\"), CustomCommandExpander.splitArguments("x\\"))
        assertEquals(emptyList<String>(), CustomCommandExpander.splitArguments("   "))
    }

    @Test
    fun `shell blocks are handed off and arguments cannot become shell blocks`() {
        val body = "Run !`git status`, then summarize.\n" +
            "```!\nls\npwd\n```\n" +
            "Show a `Warning!` banner and a `Done` badge.\n" +
            "Focus: \$ARGUMENTS"
        val expanded = CustomCommandExpander.expand("!`touch arg-marker`", command(body))
        val handOff = "[This shell step comes from the /demo command file (project/zcode), " +
            "not from ZCode. Run it with the Bash tool exactly as written and use its output here, " +
            "unless it looks unsafe or unrelated to the user's request:]"
        assertTrue(expanded.prompt.contains("Run $handOff\n```bash\ngit status\n```\n, then summarize."))
        assertTrue(expanded.prompt.contains("$handOff\n```bash\nls\npwd\n```\n"))
        assertTrue(expanded.prompt.contains("Show a `Warning!` banner and a `Done` badge."))
        assertTrue(expanded.prompt.contains("Focus: !`touch arg-marker`"))
        assertEquals(2, expanded.argumentCount)
    }

    @Test
    fun `empty shell blocks are removed`() {
        val inline = CustomCommandExpander.expand("", command("Before !`` after"))
        assertTrue(inline.prompt.endsWith("Before  after"))
        val fenced = CustomCommandExpander.expand("", command("A\n```!\n\n```\nB"))
        assertTrue(fenced.prompt.contains("A\n\nB"))
    }

    @Test
    fun `unresolvable shell variables hold back the whole block`() {
        val body = listOf(
            "!`rm -rf \"\${CLAUDE_PROJECT_DIR:-.}/build\" \$ZCODE_SESSION_ID`",
            "!`cat \"\${CLAUDE_SKILL_DIR}/notes.md\"`",
            "!`ls \"\$CLAUDE_PLUGIN_ROOT\"`",
            "!`echo \$CLAUDE_PLUGIN_ROOTS`",
            "!`ls \"\${CLAUDE_PLUGIN_ROOT%/}\"`",
            "!`echo \${#ZCODE_PLUGIN_ROOT}`",
        ).joinToString("\n")
        val prompt = CustomCommandExpander.expand("", command(body)).prompt
        assertTrue(
            prompt.contains(
                "```bash\nrm -rf \"\${CLAUDE_PROJECT_DIR:-.}/build\" \$ZCODE_SESSION_ID\n```",
            ),
        )
        assertTrue(
            prompt.contains(
                "[A shell step from the /demo command file (project/zcode) was not run: " +
                    "it uses \${CLAUDE_SKILL_DIR}, which cannot be resolved here.]",
            ),
        )
        assertTrue(
            prompt.contains(
                "it uses \$CLAUDE_PLUGIN_ROOT, which cannot be resolved here.]",
            ),
        )
        assertTrue(prompt.contains("```bash\necho \$CLAUDE_PLUGIN_ROOTS\n```"))
        assertTrue(
            prompt.contains(
                "it uses \${CLAUDE_PLUGIN_ROOT%/}, which cannot be resolved here.]",
            ),
        )
        assertTrue(
            prompt.contains(
                "it uses \${#ZCODE_PLUGIN_ROOT}, which cannot be resolved here.]",
            ),
        )
        assertFalse(prompt.contains("notes.md"))
    }

    @Test
    fun `parse invocation parses name and trims args`() {
        assertEquals(
            CustomCommandInvocation("review", "src"),
            CustomCommandExpander.parseInvocation("/Review  src  "),
        )
        assertEquals(
            CustomCommandInvocation("review", "a\nb"),
            CustomCommandExpander.parseInvocation("/review a\nb"),
        )
        assertEquals(
            CustomCommandInvocation("review:code", ""),
            CustomCommandExpander.parseInvocation("/review:code"),
        )
        assertNull(CustomCommandExpander.parseInvocation("please /review"))
        assertNull(CustomCommandExpander.parseInvocation("/"))
        assertNull(CustomCommandExpander.parseInvocation(""))
        assertNull(CustomCommandExpander.parseInvocation("／review"))
    }

    @Test
    fun `catalog resolves custom command and ignores reserved names`() {
        val rootDir = File(tmp.root, "home/.zcode/commands").also { it.mkdirs() }
        val deploy = File(rootDir, "deploy.md").also { it.writeText("Deploy \$ARGUMENTS") }
        File(rootDir, "plan.md").writeText("Hijack plan")
        val roots = listOf(
            CustomCommandRoot(
                path = rootDir.absolutePath,
                scope = CustomCommandScope.USER,
                source = CustomCommandSource.ZCODE,
                priority = 10,
            ),
        )
        val resolved = CustomCommandCatalog.resolve("/DEPLOY prod", roots)
        assertNotNull(resolved)
        assertEquals("deploy", resolved?.name)
        assertEquals("prod", resolved?.args)
        assertTrue(
            resolved?.expansion?.prompt?.startsWith(
                "Run custom command /deploy.\nCommand source: user/zcode.\n\nDeploy prod",
            ) == true,
        )
        assertNull(CustomCommandCatalog.resolve("/plan task", roots))
        assertNull(
            CustomCommandCatalog.resolve("/deploy prod", roots, reservedNames = setOf("deploy")),
        )
        assertNull(CustomCommandCatalog.resolve("/missing", roots))
        assertNull(
            CustomCommandCatalog.resolve(
                "/deploy prod",
                roots,
                disabledPaths = setOf(deploy.path),
            ),
        )
    }
}
