@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-53] Custom command discovery, frontmatter, names, limits and roots. */
class CustomCommandConfigTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun root(
        relative: String,
        scope: CustomCommandScope = CustomCommandScope.PROJECT,
        source: CustomCommandSource = CustomCommandSource.ZCODE,
        priority: Int = 30,
    ): CustomCommandRoot {
        val dir = File(tmp.root, relative).also { it.mkdirs() }
        return CustomCommandRoot(dir.absolutePath, scope, source, priority)
    }

    private fun write(relative: String, content: String): File {
        val file = File(tmp.root, relative)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return file
    }

    @Test
    fun `discover parses all six frontmatter keys and relative path names`() {
        val roots = listOf(root("project/.zcode/commands"))
        write(
            "project/.zcode/commands/review/Code.md",
            """
            ---
            description: "Review code"
            allowed-tools: [Read, Bash]
            argument-hint: [target]
            disable-noninteractive: true
            model: gpt-5
            skills: [alpha, beta]
            ---
            # Body
            Do the thing.
            """.trimIndent(),
        )
        write("project/.zcode/commands/simple.md", "Just a body.")
        val outcome = CustomCommandCatalog.discover(roots)
        assertTrue(outcome.diagnostics.isEmpty())
        assertEquals(2, outcome.totalDiscovered)
        val review = outcome.commands.first { it.name == "review:code" }
        assertEquals("Review code", review.description)
        assertEquals(listOf("Read", "Bash"), review.allowedTools)
        assertEquals("[target]", review.argumentHint)
        assertTrue(review.disableNonInteractive)
        assertEquals("gpt-5", review.model)
        assertEquals(listOf("alpha", "beta"), review.skills)
        assertEquals(
            listOf(
                "description",
                "allowed-tools",
                "argument-hint",
                "disable-noninteractive",
                "model",
                "skills",
            ),
            review.frontmatterKeys,
        )
        assertEquals(CustomCommandScope.PROJECT, review.scope)
        assertEquals(CustomCommandSource.ZCODE, review.source)
        assertEquals("Just a body.", outcome.commands.first { it.name == "simple" }.description)
        assertEquals(listOf("review:code", "simple"), outcome.commands.map { it.name })
    }

    @Test
    fun `duplicate name keeps first root and warns`() {
        val userRoot = root("home/.zcode/commands", CustomCommandScope.USER, CustomCommandSource.ZCODE, 10)
        val projectRoot = root("project/.zcode/commands")
        write("home/.zcode/commands/shared.md", "User body")
        write("project/.zcode/commands/shared.md", "Project body")
        val outcome = CustomCommandCatalog.discover(listOf(projectRoot, userRoot))
        assertEquals(1, outcome.commands.size)
        assertEquals("User body", CustomCommandCatalog.load("shared", listOf(userRoot))?.content)
        assertEquals(
            File(tmp.root, "home/.zcode/commands/shared.md").absolutePath,
            outcome.commands.single().path,
        )
        assertEquals(2, outcome.totalDiscovered)
        val warning = outcome.diagnostics.single()
        assertEquals(CustomCommandDiagnosticCode.DUPLICATE_NAME, warning.code)
        assertEquals(CustomCommandDiagnosticSeverity.WARNING, warning.severity)
        assertEquals("shared", warning.commandName)
    }

    @Test
    fun `nested path becomes colon name and invalid names are rejected`() {
        val roots = listOf(root("commands"))
        write("commands/Upper/MyCmd.md", "Body")
        write("commands/-bad.md", "Body")
        write("commands/has space.md", "Body")
        write("commands/${"a".repeat(65)}.md", "Body")
        val outcome = CustomCommandCatalog.discover(roots)
        assertEquals(listOf("upper:mycmd"), outcome.commands.map { it.name })
        assertEquals(1, outcome.totalDiscovered)
        val invalid = outcome.diagnostics.filter { it.code == CustomCommandDiagnosticCode.INVALID_NAME }
        assertEquals(3, invalid.size)
        assertTrue(invalid.all { it.severity == CustomCommandDiagnosticSeverity.ERROR })
    }

    @Test
    fun `recursive scan honors depth twelve`() {
        val roots = listOf(root("commands"))
        val chain12 = (1..12).joinToString("/") { "d$it" }
        val chain13 = (1..13).joinToString("/") { "x$it" }
        write("commands/$chain12/at12.md", "Body at twelve")
        write("commands/$chain13/at13.md", "Body at thirteen")
        val outcome = CustomCommandCatalog.discover(roots)
        assertEquals(1, outcome.commands.size)
        assertEquals("d1:d2:d3:d4:d5:d6:d7:d8:d9:d10:d11:d12:at12", outcome.commands.single().name)
        assertTrue(outcome.diagnostics.isEmpty())
    }

    @Test
    fun `unknown frontmatter keys and invalid lines warn without dropping command`() {
        val roots = listOf(root("commands"))
        write(
            "commands/meta.md",
            """
            ---
            description: Demo
            foo: bar
            not a pair
            ---
            Body
            """.trimIndent(),
        )
        val outcome = CustomCommandCatalog.discover(roots)
        val command = outcome.commands.single()
        assertEquals("Demo", command.description)
        assertTrue(command.frontmatterKeys.contains("foo"))
        val unknown = outcome.diagnostics.first {
            it.code == CustomCommandDiagnosticCode.UNKNOWN_FRONTMATTER
        }
        assertEquals(CustomCommandDiagnosticSeverity.WARNING, unknown.severity)
        val invalid = outcome.diagnostics.first {
            it.code == CustomCommandDiagnosticCode.INVALID_FRONTMATTER
        }
        assertEquals(CustomCommandDiagnosticSeverity.WARNING, invalid.severity)
    }

    @Test
    fun `description falls back to first body line and empty command is skipped`() {
        val roots = listOf(root("commands"))
        write("commands/crlf.md", "\uFEFF---\r\ndescription: Windows\r\n---\r\nBody")
        write("commands/fallback.md", "## Review this\nMore")
        write("commands/bullet.md", "- Bullet text")
        write("commands/empty.md", "   \n\t\n")
        val outcome = CustomCommandCatalog.discover(roots)
        assertEquals(
            mapOf(
                "bullet" to "Bullet text",
                "crlf" to "Windows",
                "fallback" to "Review this",
            ),
            outcome.commands.associate { it.name to it.description },
        )
        assertTrue(
            outcome.diagnostics.any {
                it.code == CustomCommandDiagnosticCode.INVALID_FRONTMATTER &&
                    it.severity == CustomCommandDiagnosticSeverity.ERROR &&
                    it.path?.endsWith("empty.md") == true
            },
        )
    }

    @Test
    fun `load strips frontmatter and truncates at max bytes`() {
        val roots = listOf(root("commands"))
        val frontmatter = "---\ndescription: Big\n---\n"
        val file = write("commands/big.md", frontmatter + "x".repeat(150_000))
        val loaded = CustomCommandCatalog.load("big", roots)
        assertNotNull(loaded)
        val content = loaded ?: return
        assertTrue(content.truncated)
        assertEquals(file.length(), content.sizeBytes)
        assertEquals(CustomCommandContract.MAX_COMMAND_BYTES, content.bytesRead)
        assertEquals(
            CustomCommandContract.MAX_COMMAND_BYTES - frontmatter.length,
            content.content.length,
        )
        assertTrue(content.content.startsWith("xxx"))
        assertFalse(content.content.contains("---"))
    }

    @Test
    fun `load accepts leading slash and lowercase name and returns null when missing`() {
        val roots = listOf(root("commands"))
        val file = write("commands/Review/Code.md", "---\ndescription: Small\n---\n\n  Body text  \n")
        val loaded = CustomCommandCatalog.load("/REVIEW:CODE", roots)
        assertNotNull(loaded)
        assertEquals("Body text", loaded?.content)
        assertEquals(file.length(), loaded?.sizeBytes)
        assertFalse(loaded?.truncated == true)
        assertEquals(file.length().toInt(), loaded?.bytesRead)
        assertNull(CustomCommandCatalog.load("missing", roots))
    }

    @Test
    fun `disabled path skips command`() {
        val roots = listOf(root("commands"))
        val first = write("commands/a.md", "A")
        write("commands/b.md", "B")
        val disabled = File(tmp.root, "commands/./a.md").path
        val outcome = CustomCommandCatalog.discover(roots, setOf(disabled))
        assertEquals(listOf("b"), outcome.commands.map { it.name })
        assertEquals(1, outcome.totalDiscovered)
        assertTrue(first.exists())
    }

    @Test
    fun `default roots follow user then project priority up to worktree root`() {
        val home = File(tmp.root, "home")
        val workspace = File(tmp.root, "repo/sub/workspace").also { it.mkdirs() }
        File(tmp.root, "repo/.git").mkdirs()
        val roots = CustomCommandRoots.defaultRoots(home, workspace)
        assertEquals(
            listOf(
                File(home, ".zcode/commands"),
                File(home, ".agents/commands"),
                File(workspace, ".zcode/commands"),
                File(workspace, ".agents/commands"),
                File(workspace.parentFile, ".zcode/commands"),
                File(workspace.parentFile, ".agents/commands"),
                File(tmp.root, "repo/.zcode/commands"),
                File(tmp.root, "repo/.agents/commands"),
            ).map { it.toPath().normalize().toString() },
            roots.map { it.path },
        )
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70, 80), roots.map { it.priority })
        assertEquals(CustomCommandScope.USER, roots[0].scope)
        assertEquals(CustomCommandScope.PROJECT, roots[2].scope)
        assertEquals(CustomCommandSource.ZCODE, roots[0].source)
        assertEquals(CustomCommandSource.AGENTS, roots[1].source)

        val plain = File(tmp.root, "plain/sub").also { it.mkdirs() }
        val plainRoots = CustomCommandRoots.defaultRoots(home, plain)
        assertEquals(4, plainRoots.size)
        assertEquals(
            File(plain, ".agents/commands").toPath().normalize().toString(),
            plainRoots.last().path,
        )
    }

    @Test
    fun `symlink markdown is followed within boundary and escaping symlink is skipped`() {
        val commandsDir = File(tmp.root, "commands").also { it.mkdirs() }
        val real = write("commands/real.md", "Real body")
        val link = File(tmp.root, "commands/link.md")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        val outside = write("outside.md", "Secret body")
        val escape = File(tmp.root, "commands/escape.md")
        Files.createSymbolicLink(escape.toPath(), outside.toPath())
        val dangling = File(tmp.root, "commands/dangling.md")
        Files.createSymbolicLink(dangling.toPath(), File(tmp.root, "missing.md").toPath())
        val root = CustomCommandRoot(
            path = commandsDir.absolutePath,
            scope = CustomCommandScope.PROJECT,
            source = CustomCommandSource.ZCODE,
            priority = 30,
            boundaryPath = commandsDir.absolutePath,
        )
        val outcome = CustomCommandCatalog.discover(listOf(root))
        assertEquals(listOf("link", "real"), outcome.commands.map { it.name })
        assertEquals("Real body", CustomCommandCatalog.load("link", listOf(root))?.content)
    }

    @Test
    fun `imported relative symlink inside user boundary is discovered`() {
        val home = File(tmp.root, "home").also { it.mkdirs() }
        val source = File(home, ".claude/commands/source.md")
        source.parentFile?.mkdirs()
        source.writeText("Imported body")
        val commandsDir = File(home, ".zcode/commands").also { it.mkdirs() }
        val link = File(commandsDir, "imported.md")
        val linkTarget = commandsDir.toPath().relativize(source.toPath())
        Files.createSymbolicLink(link.toPath(), linkTarget)
        val roots = CustomCommandRoots.userRoots(home)
        val outcome = CustomCommandCatalog.discover(roots)
        assertEquals(listOf("imported"), outcome.commands.map { it.name })
        assertEquals("Imported body", CustomCommandCatalog.load("imported", roots)?.content)
    }
}
