package com.openminis.app.tools

import android.content.Context
import com.openminis.app.engine.CustomCommandCatalog
import com.openminis.app.engine.CustomCommandContent
import com.openminis.app.engine.CustomCommandContract
import com.openminis.app.engine.CustomCommandLoadOutcome
import com.openminis.app.engine.CustomCommandResolution
import com.openminis.app.engine.CustomCommandRoot
import com.openminis.app.engine.CustomCommandRoots
import com.openminis.app.engine.CustomCommandScope
import com.openminis.app.engine.ExternalCommandAgent
import com.openminis.app.engine.ExternalCommandImportMode
import com.openminis.app.engine.ExternalCommandImportOutcome
import com.openminis.app.engine.ExternalCommandImporter
import com.openminis.app.engine.ExternalCommandSourceRoot
import com.openminis.app.sandbox.RootfsManager
import java.io.File

/**
 * [P-53] Android/PRoot adapter for user Markdown commands.
 *
 * Guest paths are mapped to app-private host paths:
 * - `/root` (PRoot `HOME`) -> `<filesDir>/alpine-rootfs/root`
 * - `/var/minis/workspace` -> shared workspace override or
 *   `<filesDir>/minis-sessions/<sessionId>/workspace`
 *
 * User roots therefore live at `<rootfs>/root/.zcode/commands` and
 * `<rootfs>/root/.agents/commands`; project roots at
 * `<workspace>/.zcode/commands` and `<workspace>/.agents/commands`.
 * External imports target `~/.zcode/commands` (Global) or
 * `<workspace>/.zcode/commands` (Project). The UI menu is parked; this
 * object is the backend service the UI handoff calls.
 */
@Suppress("TooManyFunctions")
object CustomCommands {
    private const val MAX_SESSION_ID_LENGTH = 128
    private const val MIN_PRINTABLE_CODE = 0x20
    private const val DELETE_CODE = 0x7F

    fun rootsFor(rootfsRoot: File, workspaceDirectory: File?): List<CustomCommandRoot> {
        val home = File(rootfsRoot, "root")
        val userRoots = CustomCommandRoots.userRoots(home)
        val projectRoots = if (workspaceDirectory == null) {
            emptyList()
        } else {
            CustomCommandRoots.projectRoots(workspaceDirectory)
        }
        return userRoots + projectRoots
    }

    fun sourceRootsFor(
        rootfsRoot: File,
        workspaceDirectory: File?,
        scope: CustomCommandScope,
        agents: Collection<ExternalCommandAgent> = ExternalCommandAgent.entries,
    ): List<ExternalCommandSourceRoot> =
        ExternalCommandImporter.sourceRoots(
            homeDirectory = File(rootfsRoot, "root"),
            workspaceDirectory = workspaceDirectory,
            scope = scope,
            agents = agents,
        )

    fun targetRootFor(
        rootfsRoot: File,
        workspaceDirectory: File?,
        targetScope: CustomCommandScope,
    ): File? = when (targetScope) {
        CustomCommandScope.USER -> File(File(rootfsRoot, "root"), ".zcode/commands")
        CustomCommandScope.PROJECT -> workspaceDirectory?.let { File(it, ".zcode/commands") }
    }

    fun targetBoundaryFor(
        rootfsRoot: File,
        workspaceDirectory: File?,
        targetScope: CustomCommandScope,
    ): File? = when (targetScope) {
        CustomCommandScope.USER -> File(rootfsRoot, "root")
        CustomCommandScope.PROJECT -> workspaceDirectory
    }

    fun workspaceDirectoryFor(filesDir: File, sessionId: String): File? {
        if (!isSafeSessionId(sessionId)) return null
        val shared = AgentWorkspaceStore.get(sessionId)
        return if (shared != null) {
            File(shared)
        } else {
            File(filesDir, "minis-sessions/$sessionId/workspace")
        }
    }

    fun roots(context: Context, sessionId: String): List<CustomCommandRoot> {
        val app = context.applicationContext
        val rootfs = RootfsManager.getInstance(app).rootfsDir
        return rootsFor(rootfs, workspaceDirectoryFor(app.filesDir, sessionId))
    }

    fun discover(
        context: Context,
        sessionId: String,
        disabledPaths: Set<String> = emptySet(),
    ): CustomCommandLoadOutcome =
        CustomCommandCatalog.discover(roots(context, sessionId), disabledPaths)

    fun load(
        context: Context,
        sessionId: String,
        name: String,
        disabledPaths: Set<String> = emptySet(),
    ): CustomCommandContent? =
        CustomCommandCatalog.load(name, roots(context, sessionId), disabledPaths)

    fun resolve(
        context: Context,
        sessionId: String,
        input: String,
        reservedNames: Set<String> = CustomCommandContract.BUILTIN_SLASH_NAMES,
        disabledPaths: Set<String> = emptySet(),
    ): CustomCommandResolution? =
        CustomCommandCatalog.resolve(input, roots(context, sessionId), reservedNames, disabledPaths)

    fun sourceRoots(
        context: Context,
        sessionId: String,
        sourceScope: CustomCommandScope,
        agents: Collection<ExternalCommandAgent> = ExternalCommandAgent.entries,
    ): List<ExternalCommandSourceRoot> {
        val app = context.applicationContext
        val rootfs = RootfsManager.getInstance(app).rootfsDir
        val workspace = workspaceDirectoryFor(app.filesDir, sessionId)
        return sourceRootsFor(rootfs, workspace, sourceScope, agents)
    }

    fun targetRoot(
        context: Context,
        sessionId: String,
        targetScope: CustomCommandScope,
    ): File? {
        val app = context.applicationContext
        val rootfs = RootfsManager.getInstance(app).rootfsDir
        return targetRootFor(rootfs, workspaceDirectoryFor(app.filesDir, sessionId), targetScope)
    }

    @Suppress("LongParameterList")
    fun importExternal(
        context: Context,
        sessionId: String,
        sourceScope: CustomCommandScope,
        targetScope: CustomCommandScope,
        mode: ExternalCommandImportMode = ExternalCommandImportMode.SYMLINK,
        agents: Collection<ExternalCommandAgent> = ExternalCommandAgent.entries,
    ): ExternalCommandImportOutcome {
        val app = context.applicationContext
        val rootfs = RootfsManager.getInstance(app).rootfsDir
        val workspace = workspaceDirectoryFor(app.filesDir, sessionId)
        val target = targetRootFor(rootfs, workspace, targetScope)
            ?: throw IllegalArgumentException("project workspace is unavailable")
        val boundary = targetBoundaryFor(rootfs, workspace, targetScope)
            ?: throw IllegalArgumentException("project workspace is unavailable")
        return ExternalCommandImporter.importAll(
            sourceRoots = sourceRootsFor(rootfs, workspace, sourceScope, agents),
            targetRoot = target,
            targetScope = targetScope,
            targetBoundary = boundary,
            mode = mode,
        )
    }

    private fun isSafeSessionId(sessionId: String): Boolean =
        hasSafeLength(sessionId) && isSafePathSegment(sessionId) && hasPrintableChars(sessionId)

    private fun hasSafeLength(sessionId: String): Boolean =
        sessionId.isNotEmpty() && sessionId.length <= MAX_SESSION_ID_LENGTH

    private fun isSafePathSegment(sessionId: String): Boolean =
        sessionId != "." && sessionId != ".." &&
            !sessionId.contains('/') && !sessionId.contains('\\')

    private fun hasPrintableChars(sessionId: String): Boolean =
        sessionId.none { it.code < MIN_PRINTABLE_CODE || it.code == DELETE_CODE }
}
