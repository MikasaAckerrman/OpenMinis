package com.openminis.app.engine

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** [P-53] External agents whose Markdown commands can be imported. */
enum class ExternalCommandAgent(
    val id: String,
    val userPath: List<String>,
    val projectPath: List<String>,
) {
    CLAUDE_CODE("claudeCode", listOf(".claude", "commands"), listOf(".claude", "commands")),
    CODEX_CLI("codexCli", listOf(".codex", "commands"), listOf(".codex", "commands")),
    OPEN_CODE("openCode", listOf(".config", "opencode", "commands"), listOf(".opencode", "commands")),
    OPEN_CLAW("openClaw", listOf(".openclaw", "commands"), listOf("commands")),
    AUGMENT("augment", listOf(".augment", "commands"), listOf(".augment", "commands")),
    CONTINUE("continue", listOf(".continue", "commands"), listOf(".continue", "commands")),
    GOOSE("goose", listOf(".config", "goose", "commands"), listOf(".goose", "commands")),
    QWEN_CODE("qwenCode", listOf(".qwen", "commands"), listOf(".qwen", "commands")),
    QODER("qode", listOf(".qoder", "commands"), listOf(".qoder", "commands")),
    QODER_CN("qodeCn", listOf(".qoder-cn", "commands"), listOf(".qoder", "commands")),
    WINDSURF("windsurf", listOf(".codeium", "windsurf", "commands"), listOf(".windsurf", "commands")),
    TRAE("trae", listOf(".trae", "commands"), listOf(".trae", "commands")),
    KIRO_CLI("kiroCli", listOf(".kiro", "commands"), listOf(".kiro", "commands")),
    ROO("roo", listOf(".roo", "commands"), listOf(".roo", "commands")),
    CODE_BUDDY("codeBuddy", listOf(".codebuddy", "commands"), listOf(".codebuddy", "commands"));

    companion object {
        fun fromId(id: String): ExternalCommandAgent? = entries.firstOrNull { it.id == id }
    }
}

/** [P-53] How an imported command file lands in the target root. */
enum class ExternalCommandImportMode { SYMLINK, COPY }

enum class ExternalCommandImportStatus(val wire: String) {
    IMPORTED("imported"),
    SKIPPED("skipped"),
    FAILED("failed"),
}

enum class ExternalCommandImportSkipReason(val wire: String) {
    TARGET_EXISTS("targetExists"),
    SAME_NAME_EXISTS("sameNameExists"),
    CROSS_SCOPE_SYMLINK("crossScopeSymlink"),
    OUTSIDE_TARGET_BOUNDARY("outsideTargetBoundary"),
}

/** [P-53] One external source root (agent + scope + absolute host path). */
data class ExternalCommandSourceRoot(
    val agent: ExternalCommandAgent,
    val scope: CustomCommandScope,
    val path: String,
)

/** [P-53] Per-file import outcome (no UI; backend/service contract). */
data class ExternalCommandImportItem(
    val agent: ExternalCommandAgent,
    val name: String,
    val relativePath: String,
    val sourcePath: String,
    val targetPath: String,
    val status: ExternalCommandImportStatus,
    val skipReason: ExternalCommandImportSkipReason? = null,
    val failure: String? = null,
)

data class ExternalCommandImportOutcome(
    val items: List<ExternalCommandImportItem>,
) {
    val importedCount: Int get() = items.count { it.status == ExternalCommandImportStatus.IMPORTED }
    val skippedCount: Int get() = items.count { it.status == ExternalCommandImportStatus.SKIPPED }
    val failedCount: Int get() = items.count { it.status == ExternalCommandImportStatus.FAILED }
}

/**
 * [P-53] Backend for external-agent `.md` command import. Only command files
 * are scanned: hidden entries are skipped, relative hierarchy is preserved,
 * existing target paths and existing command names are skipped (never
 * overwritten), and symlinks are relative so the same import works both on
 * the host and inside the PRoot rootfs bind.
 */
@Suppress("TooManyFunctions")
object ExternalCommandImporter {
    fun sourceRoots(
        homeDirectory: File,
        workspaceDirectory: File?,
        scope: CustomCommandScope? = null,
        agents: Collection<ExternalCommandAgent> = ExternalCommandAgent.entries,
    ): List<ExternalCommandSourceRoot> {
        val selected = agents.toSet()
        val ordered = ExternalCommandAgent.entries.filter { it in selected }
        val roots = ArrayList<ExternalCommandSourceRoot>()
        val seenPaths = HashSet<String>()
        if (scope == null || scope == CustomCommandScope.USER) {
            for (agent in ordered) {
                addUniqueRoot(
                    roots,
                    seenPaths,
                    agent,
                    CustomCommandScope.USER,
                    pathUnder(homeDirectory, agent.userPath),
                )
            }
        }
        if ((scope == null || scope == CustomCommandScope.PROJECT) && workspaceDirectory != null) {
            for (agent in ordered) {
                addUniqueRoot(
                    roots,
                    seenPaths,
                    agent,
                    CustomCommandScope.PROJECT,
                    pathUnder(workspaceDirectory, agent.projectPath),
                )
            }
        }
        return roots
    }

    fun scanMarkdownFiles(root: File): List<File> {
        if (!Files.isDirectory(root.toPath())) return emptyList()
        val found = ArrayList<File>()
        scanSourceDirectory(root, root, 0, found)
        found.sortBy { CustomCommandNaming.relativePath(root, it) }
        return found
    }

    fun importAll(
        sourceRoots: List<ExternalCommandSourceRoot>,
        targetRoot: File,
        targetScope: CustomCommandScope,
        targetBoundary: File,
        mode: ExternalCommandImportMode,
    ): ExternalCommandImportOutcome {
        val target = targetRoot.absoluteFile.toPath().normalize().toFile()
        val boundary = canonicalBoundary(targetBoundary)
        val existingNames = collectExistingNames(target)
        val seenSourcePaths = HashSet<String>()
        val items = ArrayList<ExternalCommandImportItem>()
        for (sourceRoot in sourceRoots) {
            val sourceDir = File(sourceRoot.path).absoluteFile.toPath().normalize().toFile()
            if (!seenSourcePaths.add(sourceDir.path)) continue
            for (source in scanMarkdownFiles(sourceDir)) {
                items.add(
                    importOne(
                        sourceRoot,
                        sourceDir,
                        source,
                        target,
                        targetScope,
                        boundary,
                        mode,
                        existingNames,
                    ),
                )
            }
        }
        return ExternalCommandImportOutcome(items)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun importOne(
        sourceRoot: ExternalCommandSourceRoot,
        sourceDir: File,
        source: File,
        target: File,
        targetScope: CustomCommandScope,
        boundary: Path,
        mode: ExternalCommandImportMode,
        existingNames: MutableSet<String>,
    ): ExternalCommandImportItem {
        val relativePath = CustomCommandNaming.relativePath(sourceDir, source)
        val name = CustomCommandNaming.fromRelativePath(relativePath)
        val targetFile = File(target, relativePath.replace('/', File.separatorChar))
        val targetPath = targetFile.toPath().toAbsolutePath().normalize().toString()
        val sourcePath = source.toPath().toAbsolutePath().normalize().toString()
        val skipReason = skipReason(
            sourceRoot,
            sourcePath,
            targetFile,
            targetScope,
            boundary,
            mode,
            existingNames,
            name,
        )
        if (skipReason != null) {
            return skippedItem(
                sourceRoot,
                name,
                relativePath,
                sourcePath,
                targetPath,
                skipReason,
            )
        }
        return try {
            copyOrLink(source, targetFile, mode)
            existingNames.add(name)
            ExternalCommandImportItem(
                agent = sourceRoot.agent,
                name = name,
                relativePath = relativePath,
                sourcePath = sourcePath,
                targetPath = targetPath,
                status = ExternalCommandImportStatus.IMPORTED,
            )
        } catch (e: IOException) {
            failedItem(sourceRoot, name, relativePath, sourcePath, targetPath, e)
        } catch (e: UnsupportedOperationException) {
            failedItem(sourceRoot, name, relativePath, sourcePath, targetPath, e)
        } catch (e: IllegalArgumentException) {
            failedItem(sourceRoot, name, relativePath, sourcePath, targetPath, e)
        } catch (e: SecurityException) {
            failedItem(sourceRoot, name, relativePath, sourcePath, targetPath, e)
        }
    }

    @Suppress("LongParameterList")
    private fun skipReason(
        sourceRoot: ExternalCommandSourceRoot,
        sourcePath: String,
        targetFile: File,
        targetScope: CustomCommandScope,
        boundary: Path,
        mode: ExternalCommandImportMode,
        existingNames: Set<String>,
        name: String,
    ): ExternalCommandImportSkipReason? = when {
        Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS) ->
            ExternalCommandImportSkipReason.TARGET_EXISTS
        name in existingNames ->
            ExternalCommandImportSkipReason.SAME_NAME_EXISTS
        mode == ExternalCommandImportMode.SYMLINK && sourceRoot.scope != targetScope ->
            ExternalCommandImportSkipReason.CROSS_SCOPE_SYMLINK
        mode == ExternalCommandImportMode.SYMLINK && !isWithinBoundary(sourcePath, boundary) ->
            ExternalCommandImportSkipReason.OUTSIDE_TARGET_BOUNDARY
        else -> null
    }

    @Suppress("LongParameterList")
    private fun skippedItem(
        sourceRoot: ExternalCommandSourceRoot,
        name: String,
        relativePath: String,
        sourcePath: String,
        targetPath: String,
        skipReason: ExternalCommandImportSkipReason,
    ): ExternalCommandImportItem = ExternalCommandImportItem(
        agent = sourceRoot.agent,
        name = name,
        relativePath = relativePath,
        sourcePath = sourcePath,
        targetPath = targetPath,
        status = ExternalCommandImportStatus.SKIPPED,
        skipReason = skipReason,
    )

    @Suppress("LongParameterList")
    private fun failedItem(
        sourceRoot: ExternalCommandSourceRoot,
        name: String,
        relativePath: String,
        sourcePath: String,
        targetPath: String,
        error: Exception,
    ): ExternalCommandImportItem = ExternalCommandImportItem(
        agent = sourceRoot.agent,
        name = name,
        relativePath = relativePath,
        sourcePath = sourcePath,
        targetPath = targetPath,
        status = ExternalCommandImportStatus.FAILED,
        failure = error.message ?: error.javaClass.simpleName,
    )

    private fun copyOrLink(
        source: File,
        target: File,
        mode: ExternalCommandImportMode,
    ) {
        val parent = target.parentFile
        if (parent != null) Files.createDirectories(parent.toPath())
        when (mode) {
            ExternalCommandImportMode.COPY -> Files.copy(source.toPath(), target.toPath())
            ExternalCommandImportMode.SYMLINK -> {
                val parentPath = parent?.toPath()
                    ?: throw IOException("target has no parent directory: ${target.path}")
                val linkTarget = parentPath.toAbsolutePath().normalize().relativize(
                    source.toPath().toAbsolutePath().normalize(),
                )
                Files.createSymbolicLink(target.toPath(), linkTarget)
            }
        }
    }

    private fun scanSourceDirectory(root: File, directory: File, depth: Int, found: MutableList<File>) {
        if (depth > CustomCommandContract.MAX_SCAN_DEPTH) return
        val stream = openDirectory(directory) ?: return
        stream.use { entries ->
            for (entry in entries) scanSourceEntry(root, entry, depth, found)
        }
    }

    private fun scanSourceEntry(root: File, entry: Path, depth: Int, found: MutableList<File>) {
        val name = entry.fileName?.toString().orEmpty()
        if (name.isEmpty() || name.startsWith(".")) return
        if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
            scanSourceDirectory(root, entry.toFile(), depth + 1, found)
        } else if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) &&
            name.endsWith(".md", ignoreCase = true)
        ) {
            found.add(entry.toFile())
        }
    }

    private fun collectExistingNames(root: File): MutableSet<String> {
        val names = HashSet<String>()
        if (Files.isDirectory(root.toPath())) collectExistingNames(root, root, 0, names)
        return names
    }

    private fun collectExistingNames(root: File, directory: File, depth: Int, names: MutableSet<String>) {
        if (depth > CustomCommandContract.MAX_SCAN_DEPTH) return
        val stream = openDirectory(directory) ?: return
        stream.use { entries ->
            for (entry in entries) collectExistingEntry(root, entry, depth, names)
        }
    }

    private fun collectExistingEntry(root: File, entry: Path, depth: Int, names: MutableSet<String>) {
        val name = entry.fileName?.toString().orEmpty()
        if (name.isEmpty() || name.startsWith(".")) return
        if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
            collectExistingNames(root, entry.toFile(), depth + 1, names)
        } else if (Files.isRegularFile(entry) && name.endsWith(".md", ignoreCase = true)) {
            val relative = CustomCommandNaming.relativePath(root, entry.toFile())
            names.add(CustomCommandNaming.fromRelativePath(relative))
        }
    }

    private fun openDirectory(directory: File): DirectoryStream<Path>? = try {
        Files.newDirectoryStream(directory.toPath())
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun pathUnder(base: File, segments: List<String>): String {
        var current = base.absoluteFile
        for (segment in segments) current = File(current, segment)
        return current.toPath().normalize().toString()
    }

    private fun addUniqueRoot(
        roots: MutableList<ExternalCommandSourceRoot>,
        seenPaths: MutableSet<String>,
        agent: ExternalCommandAgent,
        scope: CustomCommandScope,
        path: String,
    ) {
        if (seenPaths.add(path)) {
            roots.add(ExternalCommandSourceRoot(agent = agent, scope = scope, path = path))
        }
    }

    private fun canonicalBoundary(directory: File): Path = try {
        directory.canonicalFile.toPath()
    } catch (_: IOException) {
        directory.absoluteFile.toPath().normalize()
    } catch (_: SecurityException) {
        directory.absoluteFile.toPath().normalize()
    }

    private fun isWithinBoundary(sourcePath: String, boundary: Path): Boolean {
        val canonical = try {
            File(sourcePath).canonicalFile.toPath()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        return canonical != null && (canonical == boundary || canonical.startsWith(boundary))
    }
}
