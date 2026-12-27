package com.openminis.app.engine

import java.io.File
import java.util.Locale

/** [P-53] Scope of a custom-command root: user home or a project directory. */
enum class CustomCommandScope(val wire: String) {
    USER("user"),
    PROJECT("project"),
}

/** [P-53] Origin of a command root: native `.zcode` or compatibility `.agents`. */
enum class CustomCommandSource(val wire: String) {
    ZCODE("zcode"),
    AGENTS("agents"),
}

/** [P-53] Severity of a discovery/parse diagnostic. */
enum class CustomCommandDiagnosticSeverity(val wire: String) {
    WARNING("warning"),
    ERROR("error"),
}

/** [P-53] Stable diagnostic codes matching the ZCode custom-command contract. */
enum class CustomCommandDiagnosticCode(val wire: String) {
    DUPLICATE_NAME("custom_command_duplicate_name"),
    INVALID_FRONTMATTER("custom_command_invalid_frontmatter"),
    INVALID_NAME("custom_command_invalid_name"),
    READ_FAILED("custom_command_read_failed"),
    ROOT_NOT_FOUND("custom_command_root_not_found"),
    SCAN_FAILED("custom_command_scan_failed"),
    TOO_LARGE("custom_command_too_large"),
    UNKNOWN_FRONTMATTER("custom_command_unknown_frontmatter"),
}

/** [P-53] One command root in discovery order (ascending [priority]). */
data class CustomCommandRoot(
    val path: String,
    val scope: CustomCommandScope,
    val source: CustomCommandSource,
    val priority: Int,
    /**
     * Optional trusted base directory for symlink resolution. Android/PRoot
     * roots bind this to the mapped guest home or project directory so a
     * symlinked command cannot read outside the sandbox; null keeps custom
     * roots unrestricted.
     */
    val boundaryPath: String? = null,
)

/** [P-53] Non-fatal discovery/parse note; errors skip the offending command. */
data class CustomCommandDiagnostic(
    val code: CustomCommandDiagnosticCode,
    val severity: CustomCommandDiagnosticSeverity,
    val message: String,
    val path: String? = null,
    val commandName: String? = null,
)

/** [P-53] Parsed metadata of one Markdown command file. */
data class CustomCommandMetadata(
    val name: String,
    val description: String,
    val allowedTools: List<String> = emptyList(),
    val argumentHint: String? = null,
    val disableNonInteractive: Boolean = false,
    val model: String? = null,
    val skills: List<String> = emptyList(),
    val frontmatterKeys: List<String> = emptyList(),
    val path: String,
    val rootPath: String,
    val scope: CustomCommandScope,
    val source: CustomCommandSource,
)

/** [P-53] Loaded command body (frontmatter stripped, byte-limited, trimmed). */
data class CustomCommandContent(
    val metadata: CustomCommandMetadata,
    val content: String,
    val bytesRead: Int,
    val sizeBytes: Long,
    val truncated: Boolean,
)

/** [P-53] Result of scanning all configured roots. */
data class CustomCommandLoadOutcome(
    val commands: List<CustomCommandMetadata>,
    val diagnostics: List<CustomCommandDiagnostic>,
    val totalDiscovered: Int,
)

/** [P-53] Result of expanding one custom-command prompt template. */
data class CustomCommandExpansion(
    val argumentCount: Int,
    val prompt: String,
    val usedArgumentsPlaceholder: Boolean,
)

/** [P-53] Parsed `/name args` invocation (ASCII slash, name lowercased). */
data class CustomCommandInvocation(
    val name: String,
    val args: String,
)

/** [P-53] Resolved invocation: loaded command plus its expanded prompt. */
data class CustomCommandResolution(
    val name: String,
    val args: String,
    val command: CustomCommandContent,
    val expansion: CustomCommandExpansion,
)

/** [P-53] Fixed contract limits and the built-in Minis slash names. */
object CustomCommandContract {
    const val MAX_SCAN_DEPTH = 12
    const val MAX_COMMAND_BYTES = 100_000
    const val MAX_DESCRIPTION_LENGTH = 1024
    const val PRIORITY_STEP = 10
    const val USER_ZCODE_PRIORITY = 10
    const val USER_AGENTS_PRIORITY = 20
    const val PROJECT_ZCODE_PRIORITY = 30
    const val PROJECT_AGENTS_PRIORITY = 40

    val NAME_PATTERN = Regex("^[a-z0-9][a-z0-9_:-]{0,63}$")

    val SAFE_FRONTMATTER_KEYS: Set<String> = setOf(
        "allowed-tools",
        "argument-hint",
        "description",
        "disable-noninteractive",
        "model",
        "skills",
    )

    /**
     * The nine built-in Minis slash commands (ids from ChatViewModel's
     * `availableSlashCommands`). Custom commands never shadow these names.
     */
    val BUILTIN_SLASH_NAMES: Set<String> = setOf(
        "clear",
        "compact",
        "export-compact",
        "import-compact",
        "compact-level",
        "memory",
        "thinking",
        "plan",
        "edit",
    )
}

/** [P-53] Relative-path to command-name conversion shared by discovery and import. */
object CustomCommandNaming {
    fun fromRelativePath(relativePath: String): String {
        val normalized = relativePath.replace('\\', '/')
        val withoutExt = if (normalized.endsWith(".md", ignoreCase = true)) {
            normalized.dropLast(".md".length)
        } else {
            normalized
        }
        return normalize(withoutExt.split('/').filter { it.isNotEmpty() }.joinToString(":"))
    }

    fun normalize(name: String): String =
        name.trim().trimStart('/').lowercase(Locale.ROOT)

    fun isValid(name: String): Boolean = CustomCommandContract.NAME_PATTERN.matches(name)

    fun relativePath(root: File, file: File): String {
        val rootPath = root.absoluteFile.toPath().normalize()
        val filePath = file.absoluteFile.toPath().normalize()
        return try {
            rootPath.relativize(filePath).toString().replace(File.separatorChar, '/')
        } catch (_: IllegalArgumentException) {
            file.name
        }
    }
}

/**
 * [P-53] Default custom-command roots, mirroring ZCode's priority order:
 * user `.zcode/commands`, user `.agents/commands`, then project
 * `.zcode/commands` / `.agents/commands` starting at the working directory and
 * walking up to the git worktree root (or just the working directory when no
 * `.git` ancestor exists). First root wins on duplicate names.
 */
object CustomCommandRoots {
    fun userRoots(homeDirectory: File): List<CustomCommandRoot> {
        val home = homeDirectory.absoluteFile
        return listOf(
            root(home, ".zcode", CustomCommandScope.USER, CustomCommandSource.ZCODE,
                CustomCommandContract.USER_ZCODE_PRIORITY),
            root(home, ".agents", CustomCommandScope.USER, CustomCommandSource.AGENTS,
                CustomCommandContract.USER_AGENTS_PRIORITY),
        )
    }

    fun projectRoots(workingDirectory: File): List<CustomCommandRoot> {
        val directories = projectDirectories(workingDirectory)
        val roots = ArrayList<CustomCommandRoot>(directories.size * 2)
        var priority = CustomCommandContract.PROJECT_ZCODE_PRIORITY
        for (directory in directories) {
            roots.add(
                root(directory, ".zcode", CustomCommandScope.PROJECT, CustomCommandSource.ZCODE, priority),
            )
            priority += CustomCommandContract.PRIORITY_STEP
            roots.add(
                root(directory, ".agents", CustomCommandScope.PROJECT, CustomCommandSource.AGENTS, priority),
            )
            priority += CustomCommandContract.PRIORITY_STEP
        }
        return roots
    }

    fun defaultRoots(homeDirectory: File, workingDirectory: File): List<CustomCommandRoot> =
        userRoots(homeDirectory) + projectRoots(workingDirectory)

    private fun root(
        base: File,
        dir: String,
        scope: CustomCommandScope,
        source: CustomCommandSource,
        priority: Int,
    ): CustomCommandRoot {
        val path = File(File(base, dir), "commands")
            .absoluteFile
            .toPath()
            .normalize()
            .toString()
        val boundary = base.absoluteFile.toPath().normalize().toString()
        return CustomCommandRoot(
            path = path,
            scope = scope,
            source = source,
            priority = priority,
            boundaryPath = boundary,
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
}
