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
import com.openminis.app.engine.SkillNotFoundError
import com.openminis.app.engine.SkillRoot
import com.openminis.app.engine.SkillRoots
import com.openminis.app.engine.SkillScope
import com.openminis.app.engine.SkillSource
import com.openminis.app.engine.SkillContent
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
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
        val rootfs = File(app.filesDir, "alpine-rootfs")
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
            boundaryPath = hostSkillsDirectory.toPath().toAbsolutePath().normalize().toString(),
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
    ): SkillLoadOutcome {
        repository.ensureLoaded()
        return snapshotFromRepository(
            skills = repository.skills.value,
            hostSkillsDirectory = hostSkillsDirectory,
            enabled = { repository.isEnabledForSession(it.id, sessionId) },
        )
    }

    fun recordSkillUse(repository: SkillRepository?, metadata: SkillMetadata) {
        repository?.recordSkillUse(metadata.id)
    }

    fun createRegistry(): SkillCatalogRegistry = SkillCatalogRegistry(
        watcherFactory = { roots -> AndroidSkillCatalogWatcher(roots) },
    )

    private val sharedRegistry: SkillCatalogRegistry by lazy { createRegistry() }

    /**
     * Opens a shared, repository-filtered view for the session. Entries are
     * ref-counted through the process registry and Minis-root skills respect
     * `SkillRepository` enabled/session overrides.
     */
    @JvmOverloads
    fun openCatalog(
        context: Context,
        sessionId: String,
        repository: SkillRepository? = null,
    ): SkillCatalogPort {
        val repo = repository ?: SkillRepository(context.applicationContext)
        repo.ensureLoaded()
        val view = runBlocking { sharedRegistry.acquire(roots(context, sessionId)) }
        return RepositoryFilteredCatalogPort(view, repo, sessionId)
    }
}

private class RepositoryFilteredCatalogPort(
    private val delegate: SkillCatalogPort,
    private val repository: SkillRepository,
    private val sessionId: String,
) : SkillCatalogPort {
    override fun currentCatalog(): SkillLoadOutcome = filter(delegate.currentCatalog())

    override suspend fun flush(): SkillLoadOutcome = filter(delegate.flush())

    override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
        val content = delegate.loadSkill(name, maxBytes)
        if (!isAllowed(content.metadata)) throw SkillNotFoundError(name)
        return content
    }

    override fun close() {
        delegate.close()
    }

    private fun filter(outcome: SkillLoadOutcome): SkillLoadOutcome =
        outcome.copy(skills = outcome.skills.filter(::isAllowed))

    private fun isAllowed(metadata: SkillMetadata): Boolean =
        metadata.source != SkillSource.MINIS ||
            repository.isEnabledForSession(metadata.id, sessionId)
}

/**
 * Android event source for skill catalog changes. Directory [FileObserver]s
 * watch existing roots (or the nearest existing ancestor up to the root's
 * boundary) and re-anchor on directory create/delete/recreate events, using
 * the directory identity to catch in-place replacement. Every relevant event
 * calls `onChange`, which [LiveSkillCatalog] tail-debounces by 300 ms and
 * runs a fresh single-flight scan. Device/real-PRoot timing is [НП]
 * (code-only P-54).
 */
class AndroidSkillCatalogWatcher(
    private val roots: List<SkillRoot>,
) : SkillCatalogWatcher {
    private var observerFactory: SkillDirectoryObserverFactory = AndroidDirectoryObserverFactory

    internal constructor(
        roots: List<SkillRoot>,
        observerFactory: SkillDirectoryObserverFactory,
    ) : this(roots) {
        this.observerFactory = observerFactory
    }

    override fun start(onChange: () -> Unit): AutoCloseable {
        val session = WatchSession(onChange)
        session.start()
        return AutoCloseable { session.close() }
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

    private fun identityOf(directory: File): String = try {
        val attributes = Files.readAttributes(
            directory.toPath(),
            BasicFileAttributes::class.java,
        )
        attributes.fileKey()?.toString() ?: directory.canonicalPath
    } catch (_: IOException) {
        directory.path
    } catch (_: SecurityException) {
        directory.path
    } catch (_: UnsupportedOperationException) {
        directory.path
    }

    private inner class WatchSession(private val onChange: () -> Unit) {
        private val lock = Any()
        private val active = HashMap<String, WatchedAnchor>()
        private var closed = false

        fun start() {
            synchronized(lock) {
                if (!closed) rebindLocked(forceRecreatePath = null)
            }
        }

        fun close() {
            val handles: List<SkillDirectoryObserverHandle>
            synchronized(lock) {
                if (closed) return
                closed = true
                handles = active.values.map { it.handle }
                active.clear()
            }
            handles.forEach { it.stop() }
        }

        fun onEvent(anchorPath: String, event: Int) {
            val notify = synchronized(lock) {
                if (closed) {
                    false
                } else {
                    val force = if ((event and SKILL_WATCH_SELF_EVENT_MASK) != 0) {
                        anchorPath
                    } else {
                        null
                    }
                    rebindLocked(force)
                    true
                }
            }
            if (notify) onChange()
        }

        private fun rebindLocked(forceRecreatePath: String?) {
            val desired = desiredAnchors()
            val iterator = active.entries.iterator()
            while (iterator.hasNext()) {
                val (path, watched) = iterator.next()
                val target = desired[path]
                val stale = target == null ||
                    target.identity != watched.identity ||
                    path == forceRecreatePath
                if (stale) {
                    iterator.remove()
                    watched.handle.stop()
                }
            }
            for ((path, target) in desired) {
                if (active.containsKey(path)) continue
                val handle = observerFactory.create(target.directory) { event, _ ->
                    onEvent(path, event)
                }
                active[path] = WatchedAnchor(handle, target.identity)
                handle.start()
            }
        }

        private fun desiredAnchors(): Map<String, DesiredAnchor> {
            val desired = LinkedHashMap<String, DesiredAnchor>()
            for (root in roots) {
                val anchor = watchDirectory(File(root.path), root.boundaryPath) ?: continue
                val directory = anchor.absoluteFile.toPath().normalize().toFile()
                val path = directory.path
                if (!desired.containsKey(path)) {
                    desired[path] = DesiredAnchor(directory, identityOf(directory))
                }
            }
            return desired
        }
    }
}

internal interface SkillDirectoryObserverHandle {
    fun start()
    fun stop()
}

internal fun interface SkillDirectoryObserverFactory {
    fun create(
        directory: File,
        emit: (Int, String?) -> Unit,
    ): SkillDirectoryObserverHandle
}

private object AndroidDirectoryObserverFactory : SkillDirectoryObserverFactory {
    override fun create(
        directory: File,
        emit: (Int, String?) -> Unit,
    ): SkillDirectoryObserverHandle = object : SkillDirectoryObserverHandle {
        @Suppress("DEPRECATION")
        private val observer = object : FileObserver(directory.absolutePath, SKILL_WATCH_EVENT_MASK) {
            override fun onEvent(event: Int, path: String?) {
                emit(event, path)
            }
        }

        override fun start() {
            observer.startWatching()
        }

        override fun stop() {
            observer.stopWatching()
        }
    }
}

private data class WatchedAnchor(
    val handle: SkillDirectoryObserverHandle,
    val identity: String,
)

private data class DesiredAnchor(
    val directory: File,
    val identity: String,
)

private val SKILL_WATCH_SELF_EVENT_MASK =
    FileObserver.DELETE_SELF or FileObserver.MOVE_SELF

private val SKILL_WATCH_EVENT_MASK = FileObserver.CREATE or
    FileObserver.DELETE or
    FileObserver.MOVED_FROM or
    FileObserver.MOVED_TO or
    FileObserver.CLOSE_WRITE or
    FileObserver.MODIFY or
    FileObserver.ATTRIB or
    SKILL_WATCH_SELF_EVENT_MASK
