package com.openminis.app.tools

import android.content.Context
import android.os.FileObserver
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.engine.LiveSkillCatalog
import com.openminis.app.engine.SkillCatalogContract
import com.openminis.app.engine.SkillCatalogPort
import com.openminis.app.engine.SkillCatalogRegistry
import com.openminis.app.engine.SkillCatalogWatcher
import com.openminis.app.engine.SkillLoadOutcome
import com.openminis.app.engine.SkillMetadata
import com.openminis.app.engine.SkillRoot
import com.openminis.app.engine.SkillRoots
import com.openminis.app.engine.SkillScope
import com.openminis.app.engine.SkillSource
import com.openminis.app.sandbox.RootfsManager
import java.io.File
import java.util.Locale

/**
 * [P-54] Android/PRoot adapter for live skills:
 * - Minis installed skills: `<filesDir>/minis-global/skills` ->
 *   `/var/minis/skills` (`minisRoot`, priority 5);
 * - PRoot user roots: `<rootfs>/root/.zcode/skills` / `.agents/skills` ->
 *   `/root/...` (priorities 10/20);
 * - project roots: `<workspace>/.zcode/skills` / `.agents/skills` ->
 *   `/var/minis/workspace/...` (priorities 30/40).
 *
 * The bridge also converts `SkillRepository.Skill` rows (existing Skills UI
 * model) into the same [SkillMetadata] so the UI handoff can keep using
 * `SkillRepository` as the enable/override authority.
 */
object SkillCatalogBridge {
    const val GUEST_MINIS_SKILLS = "/var/minis/skills"
    const val GUEST_HOME = "/root"
    const val GUEST_WORKSPACE = "/var/minis/workspace"

    fun minisSkillsDirectory(filesDir: File): File =
        File(filesDir, "minis-global/skills")

    fun rootsFor(
        filesDir: File,
        rootfsRoot: File? = null,
        workspaceDirectory: File? = null,
    ): List<SkillRoot> {
        val roots = ArrayList<SkillRoot>()
        roots.add(
            SkillRoots.minisRoot(
                minisSkillsDirectory(filesDir),
                guestRoot = GUEST_MINIS_SKILLS,
            ),
        )
        if (rootfsRoot != null) {
            roots.addAll(SkillRoots.userRoots(File(rootfsRoot, "root"), guestHome = GUEST_HOME))
        }
        if (workspaceDirectory != null) {
            roots.addAll(
                SkillRoots.projectRootsAt(workspaceDirectory, guestWorkspace = GUEST_WORKSPACE),
            )
        }
        return roots.sortedBy { it.priority }
    }

    fun roots(context: Context, sessionId: String): List<SkillRoot> {
        val app = context.applicationContext
        val rootfs = RootfsManager.getInstance(app).rootfsDir
        val workspace = CustomCommands.workspaceDirectoryFor(app.filesDir, sessionId)
        return rootsFor(app.filesDir, rootfs, workspace)
    }

    fun metadataFromRepositorySkill(
        skill: SkillRepository.Skill,
        hostSkillsDirectory: File,
    ): SkillMetadata {
        val guestRoot = GUEST_MINIS_SKILLS
        val guestDirectory = "$guestRoot/${skill.id}"
        val hostDirectory = File(hostSkillsDirectory, skill.id).absolutePath
        return SkillMetadata(
            name = skill.name,
            id = skill.id,
            description = skill.description,
            whenToUse = null,
            qualifiedName = null,
            path = "$guestDirectory/${SkillCatalogContract.SKILL_FILE_NAME}",
            directory = guestDirectory,
            rootPath = guestRoot,
            hostPath = File(hostDirectory, SkillCatalogContract.SKILL_FILE_NAME).absolutePath,
            hostDirectory = hostDirectory,
            scope = SkillScope.USER,
            source = SkillSource.MINIS,
            safeToAutoLoad = true,
            frontmatterKeys = listOf("name", "description", "version"),
            allowImplicitInvocation = true,
        )
    }

    fun snapshotFromRepository(
        skills: List<SkillRepository.Skill>,
        hostSkillsDirectory: File,
        enabled: (SkillRepository.Skill) -> Boolean = { true },
    ): SkillLoadOutcome {
        val list = skills.filter(enabled)
            .map { metadataFromRepositorySkill(it, hostSkillsDirectory) }
            .sortedWith(
                compareBy<SkillMetadata> { it.displayName.lowercase(Locale.ROOT) }
                    .thenBy { it.displayName },
            )
        return SkillLoadOutcome(skills = list, diagnostics = emptyList(), totalDiscovered = list.size)
    }

    fun snapshotFromRepository(
        repository: SkillRepository,
        sessionId: String,
        hostSkillsDirectory: File,
    ): SkillLoadOutcome = snapshotFromRepository(
        skills = repository.skills.value,
        hostSkillsDirectory = hostSkillsDirectory,
        enabled = { repository.isEnabledForSession(it.id, sessionId) },
    )

    fun recordSkillUse(repository: SkillRepository?, metadata: SkillMetadata) {
        repository?.recordSkillUse(metadata.id)
    }

    fun createRegistry(): SkillCatalogRegistry = SkillCatalogRegistry(
        watcherFactory = { roots -> AndroidSkillCatalogWatcher(roots) },
    )

    fun openCatalog(context: Context, sessionId: String): SkillCatalogPort {
        val roots = roots(context, sessionId)
        return LiveSkillCatalog(
            roots = roots,
            watcher = AndroidSkillCatalogWatcher(roots),
        )
    }
}

/**
 * Android event source for skill catalog changes. Directory [FileObserver]s
 * watch existing roots and the nearest existing ancestor for a missing root;
 * every event calls `onChange`, which [LiveSkillCatalog] tail-debounces by
 * 300 ms. Device/real-PRoot timing is [НП] (code-only P-54).
 */
class AndroidSkillCatalogWatcher(
    private val roots: List<SkillRoot>,
) : SkillCatalogWatcher {
    override fun start(onChange: () -> Unit): AutoCloseable {
        val seen = HashSet<String>()
        val watchers = roots.mapNotNull { root ->
            val directory = watchDirectory(File(root.path), root.boundaryPath)
                ?: return@mapNotNull null
            if (seen.add(directory.path)) {
                createObserver(directory, onChange).also { it.startWatching() }
            } else {
                null
            }
        }
        return AutoCloseable {
            for (watcher in watchers) {
                watcher.stopWatching()
            }
        }
    }

    internal fun anchorDirectory(root: File, boundaryPath: String?): File? =
        watchDirectory(root, boundaryPath)

    private fun watchDirectory(root: File, boundaryPath: String?): File? {
        if (root.isDirectory) return root
        val bound = anchorBound(root, boundaryPath)
        var current = root.parentFile
        var found: File? = null
        while (current != null && found == null) {
            if (current.isDirectory) {
                found = current
            } else if (bound != null && current.path == bound.path) {
                current = null
            } else {
                val parent = current.parentFile
                current = if (parent == null || parent.path == current.path) null else parent
            }
        }
        return found
    }

    /**
     * Nearest allowed anchor: the root's boundary (inclusive), or the parent
     * when the boundary is the root itself (Minis root: `<minis-global>/skills`).
     */
    private fun anchorBound(root: File, boundaryPath: String?): File? {
        val boundary = boundaryPath?.let { File(it).absoluteFile.toPath().normalize() }
            ?: return null
        val rootPath = root.absoluteFile.toPath().normalize()
        return when {
            rootPath == boundary -> boundary.toFile().parentFile
            rootPath.startsWith(boundary) -> boundary.toFile()
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    private fun createObserver(directory: File, onChange: () -> Unit): FileObserver =
        object : FileObserver(directory.absolutePath, EVENT_MASK) {
            override fun onEvent(event: Int, path: String?) {
                onChange()
            }
        }

    private companion object {
        const val EVENT_MASK = FileObserver.CREATE or
            FileObserver.DELETE or
            FileObserver.MOVED_FROM or
            FileObserver.MOVED_TO or
            FileObserver.CLOSE_WRITE or
            FileObserver.MODIFY or
            FileObserver.ATTRIB or
            FileObserver.DELETE_SELF or
            FileObserver.MOVE_SELF
    }
}
