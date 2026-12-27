@file:Suppress("MagicNumber")

package com.openminis.app.tools

import com.openminis.app.engine.CustomCommandScope
import com.openminis.app.engine.CustomCommandSource
import com.openminis.app.engine.ExternalCommandAgent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-53] Android/PRoot host-path mapping for custom commands and external import. */
class CustomCommandsPathTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun normalized(file: File): String = file.absoluteFile.toPath().normalize().toString()

    @Test
    fun `rootsFor maps guest roots to rootfs and workspace host paths`() {
        val rootfs = File(tmp.root, "alpine-rootfs").also { it.mkdirs() }
        val workspace = File(tmp.root, "session/workspace").also { it.mkdirs() }
        val roots = CustomCommands.rootsFor(rootfs, workspace)
        assertEquals(4, roots.size)
        assertEquals(
            listOf(
                normalized(File(rootfs, "root/.zcode/commands")),
                normalized(File(rootfs, "root/.agents/commands")),
                normalized(File(workspace, ".zcode/commands")),
                normalized(File(workspace, ".agents/commands")),
            ),
            roots.map { it.path },
        )
        assertEquals(listOf(10, 20, 30, 40), roots.map { it.priority })
        assertEquals(CustomCommandScope.USER, roots[0].scope)
        assertEquals(CustomCommandSource.ZCODE, roots[0].source)
        assertEquals(CustomCommandScope.USER, roots[1].scope)
        assertEquals(CustomCommandSource.AGENTS, roots[1].source)
        assertEquals(CustomCommandScope.PROJECT, roots[2].scope)
        assertEquals(CustomCommandScope.PROJECT, roots[3].scope)
        assertEquals(2, CustomCommands.rootsFor(rootfs, null).size)
    }

    @Test
    fun `source and target roots map global and project scopes`() {
        val rootfs = File(tmp.root, "alpine-rootfs").also { it.mkdirs() }
        val workspace = File(tmp.root, "session/workspace").also { it.mkdirs() }
        val userSources = CustomCommands.sourceRootsFor(
            rootfs,
            workspace,
            CustomCommandScope.USER,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        assertEquals(1, userSources.size)
        assertEquals(
            normalized(File(rootfs, "root/.claude/commands")),
            userSources.single().path,
        )
        assertEquals(CustomCommandScope.USER, userSources.single().scope)
        val projectSources = CustomCommands.sourceRootsFor(
            rootfs,
            workspace,
            CustomCommandScope.PROJECT,
            listOf(ExternalCommandAgent.CLAUDE_CODE),
        )
        assertEquals(
            normalized(File(workspace, ".claude/commands")),
            projectSources.single().path,
        )
        assertEquals(CustomCommandScope.PROJECT, projectSources.single().scope)
        val userTarget = CustomCommands.targetRootFor(rootfs, workspace, CustomCommandScope.USER)
            ?: error("no user target")
        val projectTarget = CustomCommands.targetRootFor(
            rootfs,
            workspace,
            CustomCommandScope.PROJECT,
        ) ?: error("no project target")
        assertEquals(normalized(File(rootfs, "root/.zcode/commands")), normalized(userTarget))
        assertEquals(normalized(File(workspace, ".zcode/commands")), normalized(projectTarget))
        assertNull(CustomCommands.targetRootFor(rootfs, null, CustomCommandScope.PROJECT))
        val userBoundary = CustomCommands.targetBoundaryFor(
            rootfs,
            workspace,
            CustomCommandScope.USER,
        ) ?: error("no user boundary")
        val projectBoundary = CustomCommands.targetBoundaryFor(
            rootfs,
            workspace,
            CustomCommandScope.PROJECT,
        ) ?: error("no project boundary")
        assertEquals(normalized(File(rootfs, "root")), normalized(userBoundary))
        assertEquals(normalized(workspace), normalized(projectBoundary))
        assertNull(CustomCommands.targetBoundaryFor(rootfs, null, CustomCommandScope.PROJECT))
    }

    @Test
    fun `workspace directory validates session id and honors shared override`() {
        val filesDir = File(tmp.root, "files").also { it.mkdirs() }
        val normal = CustomCommands.workspaceDirectoryFor(filesDir, "sess-1")
            ?: error("normal session must resolve")
        assertEquals(
            normalized(File(filesDir, "minis-sessions/sess-1/workspace")),
            normalized(normal),
        )
        assertNull(CustomCommands.workspaceDirectoryFor(filesDir, ""))
        assertNull(CustomCommands.workspaceDirectoryFor(filesDir, ".."))
        assertNull(CustomCommands.workspaceDirectoryFor(filesDir, "../escape"))
        assertNull(CustomCommands.workspaceDirectoryFor(filesDir, "a/b"))
        assertNull(CustomCommands.workspaceDirectoryFor(filesDir, "a\\b"))
        val shared = File(tmp.root, "shared-workspace").also { it.mkdirs() }
        val sessionId = "shared-${System.nanoTime()}"
        AgentWorkspaceStore.set(sessionId, shared.absolutePath)
        try {
            val resolved = CustomCommands.workspaceDirectoryFor(filesDir, sessionId)
                ?: error("shared workspace must resolve")
            assertEquals(normalized(shared), normalized(resolved))
        } finally {
            AgentWorkspaceStore.clear(sessionId)
        }
    }
}
