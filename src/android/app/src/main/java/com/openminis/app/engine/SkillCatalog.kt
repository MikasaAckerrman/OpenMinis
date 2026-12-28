package com.openminis.app.engine

import java.io.File

/** [P-54] Where a skill root lives: user home, project workspace, or system. */
enum class SkillScope(val wire: String) {
    USER("user"),
    PROJECT("project"),
    SYSTEM("system"),
}

/** [P-54] Skill ecosystem a root belongs to. */
enum class SkillSource(val wire: String) {
    ZCODE("zcode"),
    AGENTS("agents"),
    MINIS("minis"),
    BUNDLED("bundled"),
}

enum class SkillDiagnosticSeverity(val wire: String) {
    WARNING("warning"),
    ERROR("error"),
}

/** [P-54] Stable diagnostic codes matching the ZCode skill contract. */
enum class SkillDiagnosticCode(val wire: String) {
    SKILL_ROOT_NOT_FOUND("skill_root_not_found"),
    SKILL_SCAN_FAILED("skill_scan_failed"),
    SKILL_READ_FAILED("skill_read_failed"),
    SKILL_MISSING_FRONTMATTER("skill_missing_frontmatter"),
    SKILL_INVALID_FRONTMATTER("skill_invalid_frontmatter"),
    SKILL_MISSING_NAME("skill_missing_name"),
    SKILL_INVALID_NAME("skill_invalid_name"),
    SKILL_MISSING_DESCRIPTION("skill_missing_description"),
    SKILL_DESCRIPTION_TOO_LONG("skill_description_too_long"),
    SKILL_UNKNOWN_FRONTMATTER("skill_unknown_frontmatter"),
    SKILL_DUPLICATE_NAME("skill_duplicate_name"),
    SKILL_TOO_LARGE("skill_too_large"),
    SKILL_NOT_FOUND("skill_not_found"),
}

/**
 * [P-54] One skill root in discovery order (ascending [priority]).
 *
 * [guestPath] maps the host root directory to the path visible to the model
 * (for Minis installed skills `/var/minis/skills`, for PRoot `/root/.zcode/skills`,
 * etc.). When null, host paths are exposed unchanged (pure JVM callers/tests).
 * [boundaryPath], when set, confines symlink targets to a trusted base directory
 * exactly like the P-53 custom-command roots.
 */
data class SkillRoot(
    val path: String,
    val scope: SkillScope,
    val source: SkillSource,
    val priority: Int,
    val guestPath: String? = null,
    val boundaryPath: String? = null,
    val namespace: String? = null,
)

/** [P-54] Parsed metadata of one SKILL.md (no body kept in the snapshot). */
data class SkillMetadata(
    val name: String,
    /** Directory-name id, matching `minis-global/skills/<id>/SKILL.md`. */
    val id: String,
    val description: String,
    val whenToUse: String? = null,
    val qualifiedName: String? = null,
    /** Model-visible SKILL.md path (guest path when the root maps one). */
    val path: String,
    /** Model-visible skill directory (base directory for relative paths). */
    val directory: String,
    /** Model-visible root path. */
    val rootPath: String,
    /** Host-visible SKILL.md path used by the loader. */
    val hostPath: String,
    val hostDirectory: String,
    val scope: SkillScope,
    val source: SkillSource,
    val safeToAutoLoad: Boolean = true,
    val frontmatterKeys: List<String> = emptyList(),
    val allowImplicitInvocation: Boolean = true,
    /** Trusted host boundary checked again right before reading the body. */
    val boundaryPath: String? = null,
) {
    val displayName: String get() = qualifiedName ?: name
}

data class SkillDiagnostic(
    val code: SkillDiagnosticCode,
    val severity: SkillDiagnosticSeverity,
    val message: String,
    val path: String? = null,
    val skillName: String? = null,
)

data class SkillLoadOutcome(
    val skills: List<SkillMetadata>,
    val diagnostics: List<SkillDiagnostic>,
    val totalDiscovered: Int,
)

/** [P-54] Body loaded on demand by the `Skill` tool. */
data class SkillContent(
    val metadata: SkillMetadata,
    val content: String,
    val baseDirectory: String,
    val bytesRead: Int,
    val sizeBytes: Long,
    val truncated: Boolean,
)

/** Port contract: snapshot in memory, load body by name, flush debounce on miss. */
interface SkillCatalogPort {
    fun currentCatalog(): SkillLoadOutcome
    suspend fun flush(): SkillLoadOutcome
    suspend fun loadSkill(
        name: String,
        maxBytes: Int = SkillCatalogContract.MAX_SKILL_BYTES,
    ): SkillContent
    fun close() {}
}

/** [P-54] Thrown when a skill is unknown after a flush retry. */
class SkillNotFoundError(val skillName: String) : Exception("Skill not found: $skillName")

/** Fixed contract limits shared by scanner, listing and the Skill tool. */
object SkillCatalogContract {
    const val WATCH_DEBOUNCE_MS = 300L
    const val MAX_SKILL_BYTES = 100_000
    const val MAX_DESCRIPTION_LENGTH = 1024
    const val MAX_LISTING_CHARS = 20_000
    const val MAX_LISTING_DESCRIPTION_CHARS = 250
    const val FINGERPRINT_LENGTH = 16
    const val SKILL_FILE_NAME = "SKILL.md"
    const val SKILL_TOOL_NAME = "Skill"
    const val LISTING_SOURCE = "skills_listing"
    const val LISTING_HEADING =
        "The following skills are available for use with the Skill tool:"

    val SAFE_FRONTMATTER_KEYS: Set<String> = setOf(
        "name",
        "description",
        "when_to_use",
        "license",
        "metadata",
    )

    /** Mirrors ZCode skill-scan-policy: content dirs and dot dirs are skipped. */
    val EXCLUDED_DIRECTORY_NAMES: Set<String> = setOf(
        "node_modules", "dist", "build", "out", "target", "vendor", "coverage",
        ".cache", ".next", ".turbo", ".venv", "__pycache__",
    )

    private val DOT_DIRECTORY_ALLOWLIST: Set<String> = setOf(".system")

    fun shouldWalkDirectory(name: String): Boolean =
        name !in EXCLUDED_DIRECTORY_NAMES &&
            (!name.startsWith(".") || name in DOT_DIRECTORY_ALLOWLIST)
}

/**
 * [P-54] Default skill roots. ZCode order: user `.zcode` then `.agents`, then
 * project directories walking up to the git worktree root (or just the working
 * directory when no `.git` ancestor exists), `.zcode` before `.agents` at each
 * level. Minis installed skills live in `<filesDir>/minis-global/skills` and map
 * to `/var/minis/skills`.
 */
object SkillRoots {
    const val MINIS_PRIORITY = 5
    const val USER_ZCODE_PRIORITY = 10
    const val USER_AGENTS_PRIORITY = 20
    const val PROJECT_ZCODE_PRIORITY = 30
    const val PROJECT_AGENTS_PRIORITY = 40
    const val PRIORITY_STEP = 10
    const val SKILLS_DIR = "skills"

    fun minisRoot(
        skillsDirectory: File,
        guestRoot: String? = "/var/minis/skills",
        priority: Int = MINIS_PRIORITY,
        boundaryPath: String? = normalize(skillsDirectory),
    ): SkillRoot {
        val host = normalize(skillsDirectory)
        return SkillRoot(
            path = host,
            scope = SkillScope.USER,
            source = SkillSource.MINIS,
            priority = priority,
            guestPath = guestRoot?.trimEnd('/'),
            boundaryPath = boundaryPath,
        )
    }

    fun userRoots(homeDirectory: File, guestHome: String? = null): List<SkillRoot> {
        val home = normalizePath(homeDirectory)
        val guest = guestHome?.trimEnd('/')
        return listOf(
            root(
                base = home,
                dotDirectory = ".zcode",
                scope = SkillScope.USER,
                source = SkillSource.ZCODE,
                priority = USER_ZCODE_PRIORITY,
                guestBase = guest,
            ),
            root(
                base = home,
                dotDirectory = ".agents",
                scope = SkillScope.USER,
                source = SkillSource.AGENTS,
                priority = USER_AGENTS_PRIORITY,
                guestBase = guest,
            ),
        )
    }

    fun projectRoots(workingDirectory: File, guestWorkspace: String? = null): List<SkillRoot> {
        val start = normalizePath(workingDirectory)
        val directories = projectDirectories(File(start))
        val roots = ArrayList<SkillRoot>(directories.size * 2)
        var priority = PROJECT_ZCODE_PRIORITY
        for (directory in directories) {
            val guestBase = if (directory.path == start) {
                guestWorkspace?.trimEnd('/')
            } else {
                null
            }
            roots.add(
                root(directory.path, ".zcode", SkillScope.PROJECT, SkillSource.ZCODE,
                    priority, guestBase),
            )
            priority += PRIORITY_STEP
            roots.add(
                root(directory.path, ".agents", SkillScope.PROJECT, SkillSource.AGENTS,
                    priority, guestBase),
            )
            priority += PRIORITY_STEP
        }
        return roots
    }

    /** Project roots only for the given workspace (used by the Android bridge). */
    fun projectRootsAt(workingDirectory: File, guestWorkspace: String? = null): List<SkillRoot> {
        val workspace = normalizePath(workingDirectory)
        val guest = guestWorkspace?.trimEnd('/')
        return listOf(
            root(
                workspace,
                ".zcode",
                SkillScope.PROJECT,
                SkillSource.ZCODE,
                PROJECT_ZCODE_PRIORITY,
                guest,
            ),
            root(
                workspace,
                ".agents",
                SkillScope.PROJECT,
                SkillSource.AGENTS,
                PROJECT_AGENTS_PRIORITY,
                guest,
            ),
        )
    }

    fun defaultRoots(
        homeDirectory: File,
        workingDirectory: File,
        guestHome: String? = null,
        guestWorkspace: String? = null,
    ): List<SkillRoot> =
        userRoots(homeDirectory, guestHome) + projectRoots(workingDirectory, guestWorkspace)

    @Suppress("LongParameterList")
    private fun root(
        base: String,
        dotDirectory: String,
        scope: SkillScope,
        source: SkillSource,
        priority: Int,
        guestBase: String?,
    ): SkillRoot {
        val path = File(File(base, dotDirectory), SKILLS_DIR)
            .toPath()
            .normalize()
            .toString()
        val guestPath = if (guestBase == null) {
            null
        } else {
            "$guestBase/$dotDirectory/$SKILLS_DIR"
        }
        return SkillRoot(
            path = path,
            scope = scope,
            source = source,
            priority = priority,
            guestPath = guestPath,
            boundaryPath = base,
        )
    }

    private fun projectDirectories(workingDirectory: File): List<File> {
        val start = workingDirectory.absoluteFile.toPath().normalize().toFile()
        val chain = ArrayList<File>()
        var current: File? = start
        var foundRoot = false
        while (current != null && !foundRoot) {
            chain.add(current)
            if (File(current, ".git").exists()) {
                foundRoot = true
            } else {
                val parent = current.parentFile
                current = if (parent != null && parent != current) parent else null
            }
        }
        return if (!foundRoot) listOf(start) else chain
    }

    private fun normalizePath(directory: File): String {
        val absolute = directory.toPath().toAbsolutePath().normalize().toFile()
        return try {
            absolute.canonicalPath
        } catch (_: java.io.IOException) {
            absolute.path
        }
    }

    private fun normalize(directory: File): String =
        directory.toPath().toAbsolutePath().normalize().toString()
}
