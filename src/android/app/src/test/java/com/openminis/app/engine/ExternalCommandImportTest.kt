@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-53] External-agent command import: sources, hierarchy, copy/symlink, skips. */
class ExternalCommandImportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var home: File
    private lateinit var workspace: File

    @Before
    fun setUp() {
        home = File(tmp.root, "home").also { it.mkdirs() }
        workspace = File(tmp.root, "workspace").also { it.mkdirs() }
    }

    private fun write(base: File, relative: String, content: String): File {
        val file = File(base, relative)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return file
    }

    private fun normalized(file: File): String =
        file.absoluteFile.toPath().normalize().toString()

    @Test
    fun `agent source roots cover supported agents with documented paths`() {
        assertEquals(15, ExternalCommandAgent.entries.size)
        assertEquals(
            setOf(
                "claudeCode", "codexCli", "openCode", "openClaw", "augment", "continue",
                "goose", "qwenCode", "qode", "qodeCn", "windsurf", "trae", "kiroCli",
                "roo", "codeBuddy",
            ),
            ExternalCommandAgent.entries.map { it.id }.toSet(),
        )
        assertTrue(ExternalCommandAgent.entries.any { it.id == "qodeCn" })
        val userRoots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.USER,
        )
        assertEquals(15, userRoots.size)
        assertEquals(
            normalized(File(home, ".claude/commands")),
            userRoots.first { it.agent == ExternalCommandAgent.CLAUDE_CODE }.path,
        )
        assertEquals(
            normalized(File(home, ".config/opencode/commands")),
            userRoots.first { it.agent == ExternalCommandAgent.OPEN_CODE }.path,
        )
        assertEquals(
            normalized(File(home, ".openclaw/commands")),
            userRoots.first { it.agent == ExternalCommandAgent.OPEN_CLAW }.path,
        )
        assertEquals(
            normalized(File(home, ".qoder-cn/commands")),
            userRoots.first { it.agent == ExternalCommandAgent.QODER_CN }.path,
        )
        assertEquals(
            normalized(File(home, ".codeium/windsurf/commands")),
            userRoots.first { it.agent == ExternalCommandAgent.WINDSURF }.path,
        )
    }

    @Test
    fun `agent project roots map documented paths, need workspace and dedupe shared paths`() {
        assertEquals(15, ExternalCommandAgent.entries.size)
        val projectRoots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
        )
        assertEquals(14, projectRoots.size)
        assertEquals(14, projectRoots.map { it.path }.toSet().size)
        assertEquals(
            normalized(File(workspace, ".claude/commands")),
            projectRoots.first { it.agent == ExternalCommandAgent.CLAUDE_CODE }.path,
        )
        assertEquals(
            normalized(File(workspace, ".opencode/commands")),
            projectRoots.first { it.agent == ExternalCommandAgent.OPEN_CODE }.path,
        )
        assertEquals(
            normalized(File(workspace, "commands")),
            projectRoots.first { it.agent == ExternalCommandAgent.OPEN_CLAW }.path,
        )
        assertEquals(
            ExternalCommandAgent.QODER,
            projectRoots.first { it.path == normalized(File(workspace, ".qoder/commands")) }.agent,
        )
        assertTrue(projectRoots.none { it.agent == ExternalCommandAgent.QODER_CN })
        assertEquals(
            normalized(File(workspace, ".windsurf/commands")),
            projectRoots.first { it.agent == ExternalCommandAgent.WINDSURF }.path,
        )
        assertEquals(0, ExternalCommandImporter.sourceRoots(home, null, CustomCommandScope.PROJECT).size)
        assertEquals(29, ExternalCommandImporter.sourceRoots(home, workspace, null).size)
    }

    @Test
    fun `copy import preserves hierarchy and skips non-markdown and hidden entries`() {
        write(workspace, ".claude/commands/review/code.md", "review code")
        write(workspace, ".claude/commands/test/code.md", "test code")
        write(workspace, ".claude/commands/root.md", "root")
        write(workspace, ".claude/commands/upper.MD", "upper")
        write(workspace, ".claude/commands/note.txt", "ignore")
        write(workspace, ".claude/commands/.hidden/secret.md", "hidden dir")
        write(workspace, ".claude/commands/.hidden.md", "hidden file")
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val target = File(workspace, ".zcode/commands")
        val outcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.COPY,
        )
        assertEquals(4, outcome.importedCount)
        assertEquals(0, outcome.skippedCount)
        assertEquals(0, outcome.failedCount)
        assertEquals(
            setOf("review:code", "test:code", "root", "upper"),
            outcome.items.map { it.name }.toSet(),
        )
        assertEquals("review code", File(target, "review/code.md").readText())
        assertEquals("test code", File(target, "test/code.md").readText())
        assertEquals("root", File(target, "root.md").readText())
        assertEquals("upper", File(target, "upper.MD").readText())
        assertFalse(File(target, "note.txt").exists())
        assertFalse(File(target, ".hidden").exists())
        assertFalse(File(target, ".hidden.md").exists())
        assertEquals(
            "review/code.md",
            outcome.items.first { it.name == "review:code" }.relativePath,
        )
    }

    @Test
    fun `symlink import creates relative links that resolve to source`() {
        val source = write(workspace, ".claude/commands/review/code.md", "review code")
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val target = File(workspace, ".zcode/commands")
        val outcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.SYMLINK,
        )
        assertEquals(1, outcome.importedCount)
        val targetFile = File(target, "review/code.md")
        assertTrue(Files.isSymbolicLink(targetFile.toPath()))
        val link = Files.readSymbolicLink(targetFile.toPath())
        assertFalse(link.isAbsolute)
        val targetParent = targetFile.parentFile?.toPath() ?: error("no parent")
        val resolved = targetParent.toAbsolutePath().normalize()
            .resolve(link)
            .normalize()
        assertEquals(source.toPath().toAbsolutePath().normalize(), resolved)
        assertEquals("review code", targetFile.readText())
    }

    @Test
    fun `existing target path and existing command name are skipped`() {
        val target = File(workspace, ".zcode/commands")
        write(target, "review:code.md", "old colon")
        write(target, "other/path/foo.md", "existing")
        write(workspace, ".claude/commands/review/code.md", "new code")
        write(workspace, ".claude/commands/other/path/foo.md", "new foo")
        write(workspace, ".claude/commands/new.md", "new")
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val outcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.COPY,
        )
        assertEquals(1, outcome.importedCount)
        assertEquals(2, outcome.skippedCount)
        assertEquals(0, outcome.failedCount)
        val byName = outcome.items.associateBy { it.name }
        assertEquals(
            ExternalCommandImportSkipReason.SAME_NAME_EXISTS,
            byName.getValue("review:code").skipReason,
        )
        assertEquals(
            ExternalCommandImportSkipReason.TARGET_EXISTS,
            byName.getValue("other:path:foo").skipReason,
        )
        assertEquals(ExternalCommandImportStatus.IMPORTED, byName.getValue("new").status)
        assertEquals("old colon", File(target, "review:code.md").readText())
        assertEquals("existing", File(target, "other/path/foo.md").readText())
        assertEquals("new", File(target, "new.md").readText())
    }

    @Test
    fun `duplicate names across agents skip later agents`() {
        write(home, ".claude/commands/review/code.md", "claude")
        write(home, ".codex/commands/review:code.md", "codex")
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.USER,
            listOf(ExternalCommandAgent.CLAUDE_CODE, ExternalCommandAgent.CODEX_CLI),
        )
        val target = File(home, ".zcode/commands")
        val outcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.USER,
            home,
            ExternalCommandImportMode.COPY,
        )
        assertEquals(2, outcome.items.size)
        assertEquals(1, outcome.importedCount)
        assertEquals(1, outcome.skippedCount)
        assertEquals(ExternalCommandAgent.CLAUDE_CODE, outcome.items[0].agent)
        assertEquals(ExternalCommandImportStatus.IMPORTED, outcome.items[0].status)
        assertEquals(ExternalCommandAgent.CODEX_CLI, outcome.items[1].agent)
        assertEquals(ExternalCommandImportStatus.SKIPPED, outcome.items[1].status)
        assertEquals(
            ExternalCommandImportSkipReason.SAME_NAME_EXISTS,
            outcome.items[1].skipReason,
        )
        assertEquals("claude", File(target, "review/code.md").readText())
        assertFalse(File(target, "review:code.md").exists())
    }

    @Test
    fun `missing source root yields nothing`() {
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.USER,
            listOf(ExternalCommandAgent.OPEN_CODE),
        )
        val target = File(home, ".zcode/commands")
        val outcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.USER,
            home,
            ExternalCommandImportMode.COPY,
        )
        assertTrue(outcome.items.isEmpty())
        assertEquals(0, outcome.importedCount)
        assertEquals(0, outcome.skippedCount)
        assertEquals(0, outcome.failedCount)
        assertFalse(target.exists())
    }

    @Test
    fun `cross scope symlink is skipped while copy import is discoverable`() {
        write(home, ".claude/commands/cross.md", "cross")
        val userRoots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.USER,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val projectTarget = File(workspace, ".zcode/commands")
        val symlinkOutcome = ExternalCommandImporter.importAll(
            userRoots,
            projectTarget,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.SYMLINK,
        )
        assertEquals(0, symlinkOutcome.importedCount)
        assertEquals(1, symlinkOutcome.skippedCount)
        assertEquals(0, symlinkOutcome.failedCount)
        assertEquals(
            ExternalCommandImportSkipReason.CROSS_SCOPE_SYMLINK,
            symlinkOutcome.items.single().skipReason,
        )
        assertFalse(
            Files.exists(
                File(projectTarget, "cross.md").toPath(),
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
        val copyOutcome = ExternalCommandImporter.importAll(
            userRoots,
            projectTarget,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.COPY,
        )
        assertEquals(1, copyOutcome.importedCount)
        val projectRoot = CustomCommandRoot(
            path = normalized(projectTarget),
            scope = CustomCommandScope.PROJECT,
            source = CustomCommandSource.ZCODE,
            priority = CustomCommandContract.PROJECT_ZCODE_PRIORITY,
            boundaryPath = normalized(workspace),
        )
        val discovered = CustomCommandCatalog.discover(listOf(projectRoot))
        assertEquals(listOf("cross"), discovered.commands.map { it.name })
    }

    @Test
    fun `reverse cross scope symlink is skipped`() {
        write(workspace, ".claude/commands/project-only.md", "project")
        val projectRoots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val userTarget = File(home, ".zcode/commands")
        val reverse = ExternalCommandImporter.importAll(
            projectRoots,
            userTarget,
            CustomCommandScope.USER,
            home,
            ExternalCommandImportMode.SYMLINK,
        )
        assertEquals(0, reverse.importedCount)
        assertEquals(1, reverse.skippedCount)
        assertEquals(
            ExternalCommandImportSkipReason.CROSS_SCOPE_SYMLINK,
            reverse.items.single().skipReason,
        )
        assertFalse(
            Files.exists(
                File(userTarget, "project-only.md").toPath(),
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
    }

    @Test
    fun `same scope symlink outside target boundary is skipped but in-boundary link is discoverable`() {
        write(workspace, ".claude/commands/inside.md", "inside")
        val roots = ExternalCommandImporter.sourceRoots(
            home,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        val otherBase = File(tmp.root, "other").also { it.mkdirs() }
        val outsideTarget = File(otherBase, ".zcode/commands")
        val outsideOutcome = ExternalCommandImporter.importAll(
            roots,
            outsideTarget,
            CustomCommandScope.PROJECT,
            otherBase,
            ExternalCommandImportMode.SYMLINK,
        )
        assertEquals(0, outsideOutcome.importedCount)
        assertEquals(1, outsideOutcome.skippedCount)
        assertEquals(
            ExternalCommandImportSkipReason.OUTSIDE_TARGET_BOUNDARY,
            outsideOutcome.items.single().skipReason,
        )
        assertFalse(
            Files.exists(
                File(outsideTarget, "inside.md").toPath(),
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
        val target = File(workspace, ".zcode/commands")
        val insideOutcome = ExternalCommandImporter.importAll(
            roots,
            target,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.SYMLINK,
        )
        assertEquals(1, insideOutcome.importedCount)
        val projectRoot = CustomCommandRoot(
            path = normalized(target),
            scope = CustomCommandScope.PROJECT,
            source = CustomCommandSource.ZCODE,
            priority = CustomCommandContract.PROJECT_ZCODE_PRIORITY,
            boundaryPath = normalized(workspace),
        )
        val discovered = CustomCommandCatalog.discover(listOf(projectRoot))
        assertEquals(listOf("inside"), discovered.commands.map { it.name })
    }

    @Test
    fun `duplicate source roots are deduplicated keeping the first agent`() {
        write(workspace, ".qoder/commands/shared.md", "shared")
        val qoderPath = normalized(File(workspace, ".qoder/commands"))
        val duplicateRoots = listOf(
            ExternalCommandSourceRoot(
                agent = ExternalCommandAgent.QODER,
                scope = CustomCommandScope.PROJECT,
                path = qoderPath,
            ),
            ExternalCommandSourceRoot(
                agent = ExternalCommandAgent.QODER_CN,
                scope = CustomCommandScope.PROJECT,
                path = qoderPath,
            ),
        )
        val target = File(workspace, ".zcode/commands")
        val outcome = ExternalCommandImporter.importAll(
            duplicateRoots,
            target,
            CustomCommandScope.PROJECT,
            workspace,
            ExternalCommandImportMode.COPY,
        )
        assertEquals(1, outcome.items.size)
        assertEquals(ExternalCommandAgent.QODER, outcome.items.single().agent)
        assertEquals(ExternalCommandImportStatus.IMPORTED, outcome.items.single().status)
        assertEquals(1, outcome.importedCount)
        assertEquals(0, outcome.skippedCount)
        assertEquals("shared", File(target, "shared.md").readText())
    }
}
