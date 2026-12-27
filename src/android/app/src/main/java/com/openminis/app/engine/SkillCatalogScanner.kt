package com.openminis.app.engine

import com.openminis.app.util.SafeDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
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

    private fun scanRoot(
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): List<SkillMetadata> {
        val directory = File(root.path)
        if (!directory.isDirectory) return emptyList()
        val boundary = root.boundaryPath?.let(::canonicalBoundary)
        val found = ArrayList<SkillMetadata>()
        val own = File(directory, SkillCatalogContract.SKILL_FILE_NAME)
        if (isWithinBoundary(own, boundary)) {
            parseIfSkillFile(own, root, diagnostics)?.let { found.add(it) }
        }
        val children = SafeDir.listFiles(directory)
        if (children == null) {
            diagnostics.add(scanFailed(root.path))
        } else {
            for (candidate in childSkillFiles(children, boundary)) {
                parseIfSkillFile(candidate, root, diagnostics)?.let { found.add(it) }
            }
        }
        return found
    }

    private fun childSkillFiles(children: List<File>, boundary: Path?): List<File> =
        children.sortedBy { it.name }.mapNotNull { child ->
            val skip = !SkillCatalogContract.shouldWalkDirectory(child.name) ||
                !isWithinBoundary(child, boundary) ||
                !child.isDirectory
            if (skip) {
                null
            } else {
                File(child, SkillCatalogContract.SKILL_FILE_NAME)
                    .takeIf { isWithinBoundary(it, boundary) }
            }
        }

    private fun parseIfSkillFile(
        file: File,
        root: SkillRoot,
        diagnostics: MutableList<SkillDiagnostic>,
    ): SkillMetadata? {
        if (!Files.isRegularFile(file.toPath())) return null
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
}
