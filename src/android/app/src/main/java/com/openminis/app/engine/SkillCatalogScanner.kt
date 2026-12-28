package com.openminis.app.engine

import com.openminis.app.util.SafeDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/** [P-54] Matches a model-requested skill name to snapshot metadata. */
object SkillCatalogMatcher {
    fun find(skills: List<SkillMetadata>, name: String): SkillMetadata? =
        skills.firstOrNull { it.name == name || it.qualifiedName == name }
            ?: skills.firstOrNull { it.id == name }

    /** Suggestion candidates: display name first, then short name (ZCode order). */
    fun suggestionCandidates(skills: List<SkillMetadata>): List<String> =
        skills.flatMap { skill ->
            if (skill.qualifiedName != null && skill.qualifiedName != skill.name) {
                listOf(skill.qualifiedName, skill.name)
            } else {
                listOf(skill.name)
            }
        }
}

/**
 * [P-54] Pure-JVM skill discovery: root scan (root SKILL.md + one-level child
 * directories), flat frontmatter parse, description truncation, disabled-path
 * filtering and path-identity dedupe. The live catalog calls this same scanner
 * on every rescan.
 */
@Suppress("TooManyFunctions")
object SkillCatalogScanner {
    fun discover(
        roots: List<SkillRoot>,
        disabledPaths: Set<String> = emptySet(),
    ): SkillLoadOutcome {
        val diagnostics = ArrayList<SkillDiagnostic>()
        val selected = LinkedHashMap<String, SkillMetadata>()
        var totalDiscovered = 0
        val enabled = disabledSet(disabledPaths)
        for (root in roots.sortedBy { it.priority }) {
            val parsedList = scanRoot(root, diagnostics)
            for (metadata in parsedList) {
                if (isDisabled(metadata.hostPath, enabled)) continue
                totalDiscovered++
                if (!selected.containsKey(metadata.hostPath)) {
                    selected[metadata.hostPath] = metadata
                }
            }
        }
        val sorted = selected.values.sortedWith(skillNameComparator())
        return SkillLoadOutcome(
            skills = sorted,
            diagnostics = diagnostics,
            totalDiscovered = totalDiscovered,
        )
    }

    fun load(
        name: String,
        roots: List<SkillRoot>,
        disabledPaths: Set<String> = emptySet(),
        maxBytes: Int = SkillCatalogContract.MAX_SKILL_BYTES,
    ): SkillContent? {
        val outcome = discover(roots, disabledPaths)
        val metadata = SkillCatalogMatcher.find(outcome.skills, name) ?: return null
        return SkillCatalogParser.readContent(metadata, maxBytes)
    }

    @Suppress("ReturnCount")
    private fun scanRoot(
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): List<SkillMetadata> {
        val directory = File(root.path)
        if (!rootDirectoryReadable(directory, root, diagnostics)) return emptyList()
        val children = SafeDir.listFiles(directory)
        if (children == null) {
            diagnostics.add(scanFailed(root.path))
            return emptyList()
        }
        val boundary = root.boundaryPath?.let(::canonicalBoundary)
        val found = ArrayList<SkillMetadata>()
        val own = File(directory, SkillCatalogContract.SKILL_FILE_NAME)
        if (isWithinBoundary(own, boundary)) {
            when (val ownRead = readRootSkill(own, root, diagnostics)) {
                RootSkillRead.Failed -> return emptyList()
                RootSkillRead.Missing -> Unit
                is RootSkillRead.Parsed -> ownRead.metadata?.let { found.add(it) }
            }
        }
        for (candidate in childSkillFiles(children, boundary, diagnostics)) {
            parseIfSkillFile(candidate, root, diagnostics)?.let { found.add(it) }
        }
        return found
    }

    @Suppress("ReturnCount")
    private fun rootDirectoryReadable(
        directory: File,
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): Boolean {
        val attributes = try {
            Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java)
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: NotDirectoryException) {
            return false
        } catch (_: IOException) {
            diagnostics.add(scanFailed(root.path))
            return false
        } catch (_: SecurityException) {
            diagnostics.add(scanFailed(root.path))
            return false
        }
        return attributes.isDirectory
    }

    @Suppress("ReturnCount")
    private fun readRootSkill(
        file: File,
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): RootSkillRead {
        val attributes = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        } catch (_: NoSuchFileException) {
            return RootSkillRead.Missing
        } catch (_: NotDirectoryException) {
            return RootSkillRead.Missing
        } catch (_: IOException) {
            diagnostics.add(scanFailed(root.path))
            return RootSkillRead.Failed
        } catch (_: SecurityException) {
            diagnostics.add(scanFailed(root.path))
            return RootSkillRead.Failed
        }
        if (!attributes.isRegularFile) return RootSkillRead.Missing
        val rawContent = try {
            String(
                SkillCatalogParser.readPrefix(file, SkillCatalogContract.MAX_SKILL_BYTES),
                Charsets.UTF_8,
            )
        } catch (e: IOException) {
            diagnostics.add(readFailed(file.path, e))
            return RootSkillRead.Parsed(null)
        } catch (e: SecurityException) {
            diagnostics.add(readFailed(file.path, e))
            return RootSkillRead.Parsed(null)
        }
        val metadata = SkillCatalogParser.parseMetadata(file, root, rawContent, diagnostics)
        return RootSkillRead.Parsed(metadata)
    }

    private fun childSkillFiles(
        children: List<File>,
        boundary: Path?,
        diagnostics: MutableList<SkillDiagnostic>,
    ): List<File> = children.sortedBy { it.name }.mapNotNull { child ->
        if (!SkillCatalogContract.shouldWalkDirectory(child.name)) return@mapNotNull null
        if (!isWithinBoundaryForScan(child, boundary, diagnostics, child.path)) {
            return@mapNotNull null
        }
        if (!isDirectoryForScan(child, diagnostics)) return@mapNotNull null
        val candidate = File(child, SkillCatalogContract.SKILL_FILE_NAME)
        candidate.takeIf {
            isWithinBoundaryForScan(it, boundary, diagnostics, child.path)
        }
    }

    private fun isDirectoryForScan(
        file: File,
        diagnostics: MutableList<SkillDiagnostic>,
    ): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).isDirectory
    } catch (_: NoSuchFileException) {
        false
    } catch (_: NotDirectoryException) {
        false
    } catch (_: IOException) {
        diagnostics.add(scanFailed(file.path))
        false
    } catch (_: SecurityException) {
        diagnostics.add(scanFailed(file.path))
        false
    }

    @Suppress("ReturnCount")
    private fun isWithinBoundaryForScan(
        file: File,
        boundary: Path?,
        diagnostics: MutableList<SkillDiagnostic>,
        entryPath: String,
    ): Boolean {
        if (boundary == null) return true
        val canonical = try {
            file.canonicalFile.toPath()
        } catch (_: IOException) {
            diagnostics.add(scanFailed(entryPath))
            return false
        } catch (_: SecurityException) {
            diagnostics.add(scanFailed(entryPath))
            return false
        }
        return canonical == boundary || canonical.startsWith(boundary)
    }

    @Suppress("ReturnCount")
    private fun parseIfSkillFile(
        file: File,
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): SkillMetadata? {
        val attributes = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: NotDirectoryException) {
            return null
        } catch (_: IOException) {
            diagnostics.add(scanFailed(file.parentFile?.path ?: file.path))
            return null
        } catch (_: SecurityException) {
            diagnostics.add(scanFailed(file.parentFile?.path ?: file.path))
            return null
        }
        if (!attributes.isRegularFile) return null
        val rawContent = try {
            String(
                SkillCatalogParser.readPrefix(file, SkillCatalogContract.MAX_SKILL_BYTES),
                Charsets.UTF_8,
            )
        } catch (e: IOException) {
            diagnostics.add(readFailed(file.path, e))
            null
        } catch (e: SecurityException) {
            diagnostics.add(readFailed(file.path, e))
            null
        }
        return rawContent?.let { SkillCatalogParser.parseMetadata(file, root, it, diagnostics) }
    }

    private fun disabledSet(disabledPaths: Set<String>): Set<String> {
        val out = HashSet<String>(disabledPaths.size * 2)
        for (path in disabledPaths) {
            val normalized = normalizePath(path)
            out.add(normalized)
            canonicalPath(normalized)?.let { out.add(it) }
        }
        return out
    }

    private fun isDisabled(hostPath: String, disabled: Set<String>): Boolean {
        if (disabled.isEmpty()) return false
        val normalized = normalizePath(hostPath)
        val canonical = canonicalPath(normalized)
        return normalized in disabled || (canonical != null && canonical in disabled)
    }

    private fun normalizePath(path: String): String =
        File(path).toPath().toAbsolutePath().normalize().toString()

    private fun canonicalPath(path: String): String? = try {
        File(path).canonicalPath
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun canonicalBoundary(path: String): Path = try {
        File(path).canonicalFile.toPath()
    } catch (_: IOException) {
        File(path).toPath().toAbsolutePath().normalize()
    } catch (_: SecurityException) {
        File(path).toPath().toAbsolutePath().normalize()
    }

    private fun isWithinBoundary(file: File, boundary: Path?): Boolean {
        if (boundary == null) return true
        val canonical = try {
            file.canonicalFile.toPath()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        return canonical != null && (canonical == boundary || canonical.startsWith(boundary))
    }

    private fun scanFailed(rootPath: String): SkillDiagnostic = SkillDiagnostic(
        code = SkillDiagnosticCode.SKILL_SCAN_FAILED,
        severity = SkillDiagnosticSeverity.WARNING,
        message = "Failed to scan skill root: $rootPath",
        path = rootPath,
    )

    private fun readFailed(path: String, error: Exception): SkillDiagnostic = SkillDiagnostic(
        code = SkillDiagnosticCode.SKILL_READ_FAILED,
        severity = SkillDiagnosticSeverity.WARNING,
        message = error.message ?: "Failed to read skill: $path",
        path = path,
    )

    private fun skillNameComparator(): Comparator<SkillMetadata> =
        compareBy<SkillMetadata> { it.displayName.lowercase(Locale.ROOT) }
            .thenBy { it.displayName }

    private sealed interface RootSkillRead {
        object Missing : RootSkillRead
        object Failed : RootSkillRead
        data class Parsed(val metadata: SkillMetadata?) : RootSkillRead
    }
}
