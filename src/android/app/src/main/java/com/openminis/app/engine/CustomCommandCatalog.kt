package com.openminis.app.engine

import com.openminis.app.util.SafeDir
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * [P-53] Custom command catalog: root scan, parse, disabled-path filtering,
 * duplicate resolution (first root wins), byte-capped load and invocation
 * resolution. Pure JVM (no Android imports) so the contract is testable
 * off-device; the Android/PRoot path adapter is `tools.CustomCommands`.
 */
@Suppress("TooManyFunctions")
object CustomCommandCatalog {
    fun discover(
        roots: List<CustomCommandRoot>,
        disabledPaths: Set<String> = emptySet(),
    ): CustomCommandLoadOutcome {
        val disabled = disabledPaths.mapTo(HashSet()) { normalizePath(it) }
        val diagnostics = ArrayList<CustomCommandDiagnostic>()
        val selected = LinkedHashMap<String, CustomCommandMetadata>()
        var totalDiscovered = 0
        val effectiveRoots = roots
            .map { it.copy(path = normalizePath(it.path)) }
            .sortedBy { it.priority }
        for (root in effectiveRoots) {
            val boundary = root.boundaryPath?.let { canonicalBoundary(it) }
            for (file in scanMarkdownFiles(File(root.path), boundary, diagnostics)) {
                totalDiscovered += recordMetadata(
                    file,
                    root,
                    disabled,
                    selected,
                    diagnostics,
                )
            }
        }
        return CustomCommandLoadOutcome(
            commands = selected.values.sortedBy { it.name },
            diagnostics = diagnostics,
            totalDiscovered = totalDiscovered,
        )
    }

    fun load(
        name: String,
        roots: List<CustomCommandRoot>,
        disabledPaths: Set<String> = emptySet(),
        maxBytes: Int = CustomCommandContract.MAX_COMMAND_BYTES,
    ): CustomCommandContent? {
        val normalizedName = CustomCommandNaming.normalize(name)
        val metadata = discover(roots, disabledPaths).commands.firstOrNull {
            it.name == normalizedName
        }
        return metadata?.let { loadContent(it, maxBytes) }
    }

    fun resolve(
        input: String,
        roots: List<CustomCommandRoot>,
        reservedNames: Set<String> = CustomCommandContract.BUILTIN_SLASH_NAMES,
        disabledPaths: Set<String> = emptySet(),
        maxBytes: Int = CustomCommandContract.MAX_COMMAND_BYTES,
    ): CustomCommandResolution? {
        val reserved = (CustomCommandContract.BUILTIN_SLASH_NAMES + reservedNames)
            .mapTo(HashSet()) { CustomCommandNaming.normalize(it) }
        val invocation = CustomCommandExpander.parseInvocation(input)
        return invocation
            ?.takeIf { it.name !in reserved }
            ?.let { call ->
                load(call.name, roots, disabledPaths, maxBytes)?.let { command ->
                    val expansion = CustomCommandExpander.expand(call.args, command)
                    CustomCommandResolution(
                        name = call.name,
                        args = call.args,
                        command = command,
                        expansion = expansion,
                    )
                }
            }
    }

    internal fun normalizePath(path: String): String =
        File(path).absoluteFile.toPath().normalize().toString()

    internal fun readPrefix(file: File, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val buffer = ByteArray(maxBytes)
        var offset = 0
        FileInputStream(file).use { stream ->
            while (offset < buffer.size) {
                val read = stream.read(buffer, offset, buffer.size - offset)
                if (read < 0) break
                offset += read
            }
        }
        return if (offset == buffer.size) buffer else buffer.copyOf(offset)
    }

    private fun recordMetadata(
        file: File,
        root: CustomCommandRoot,
        disabled: Set<String>,
        selected: MutableMap<String, CustomCommandMetadata>,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): Int {
        val metadata = parseFile(file, root, diagnostics)
        return if (metadata == null || metadata.path in disabled) {
            0
        } else {
            if (selected.containsKey(metadata.name)) {
                diagnostics.add(duplicateDiagnostic(metadata))
            } else {
                selected[metadata.name] = metadata
            }
            1
        }
    }

    private fun parseFile(
        file: File,
        root: CustomCommandRoot,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): CustomCommandMetadata? {
        val path = normalizePath(file.path)
        val rawContent = try {
            String(
                readPrefix(file, CustomCommandContract.MAX_COMMAND_BYTES),
                StandardCharsets.UTF_8,
            )
        } catch (e: IOException) {
            diagnostics.add(readFailed(path, e))
            null
        } catch (e: SecurityException) {
            diagnostics.add(readFailed(path, e))
            null
        }
        return rawContent?.let { CustomCommandParser.parseMetadata(file, root, it, diagnostics) }
    }

    private fun loadContent(metadata: CustomCommandMetadata, maxBytes: Int): CustomCommandContent? {
        val file = File(metadata.path)
        val cap = maxBytes.coerceAtLeast(0)
        val sizeBytes = file.length()
        val truncated = sizeBytes > cap
        val bytes = try {
            if (truncated) readPrefix(file, cap) else file.readBytes()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        return bytes?.let { read ->
            val content = CustomCommandParser
                .stripFrontmatter(String(read, StandardCharsets.UTF_8))
                .trim()
            CustomCommandContent(
                metadata = metadata,
                content = content,
                bytesRead = read.size,
                sizeBytes = sizeBytes,
                truncated = truncated,
            )
        }
    }

    private fun duplicateDiagnostic(metadata: CustomCommandMetadata): CustomCommandDiagnostic =
        CustomCommandDiagnostic(
            code = CustomCommandDiagnosticCode.DUPLICATE_NAME,
            severity = CustomCommandDiagnosticSeverity.WARNING,
            message = "Duplicate custom command ignored: ${metadata.name}",
            path = metadata.path,
            commandName = metadata.name,
        )

    private fun scanMarkdownFiles(
        root: File,
        boundary: Path?,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): List<File> {
        if (!root.isDirectory) return emptyList()
        val found = ArrayList<File>()
        scanDirectory(root, boundary, 0, diagnostics, found)
        return found.sortedBy { CustomCommandNaming.relativePath(root, it) }
    }

    private fun scanDirectory(
        directory: File,
        boundary: Path?,
        depth: Int,
        diagnostics: MutableList<CustomCommandDiagnostic>,
        found: MutableList<File>,
    ) {
        if (depth > CustomCommandContract.MAX_SCAN_DEPTH) return
        val children = SafeDir.listFiles(directory)
        if (children == null) {
            diagnostics.add(scanFailedDiagnostic(directory))
            return
        }
        for (child in children.sortedBy { it.name }) {
            if (!isWithinBoundary(child, boundary)) continue
            if (child.isDirectory) {
                scanDirectory(child, boundary, depth + 1, diagnostics, found)
            } else if (child.isFile && child.name.endsWith(".md", ignoreCase = true)) {
                found.add(child)
            }
        }
    }

    private fun canonicalBoundary(path: String): Path = try {
        File(path).canonicalFile.toPath()
    } catch (_: IOException) {
        File(path).absoluteFile.toPath().normalize()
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

    private fun scanFailedDiagnostic(directory: File): CustomCommandDiagnostic =
        CustomCommandDiagnostic(
            code = CustomCommandDiagnosticCode.SCAN_FAILED,
            severity = CustomCommandDiagnosticSeverity.WARNING,
            message = "Failed to scan command directory: ${directory.path}",
            path = directory.path,
        )

    private fun readFailed(path: String, error: Exception): CustomCommandDiagnostic =
        CustomCommandDiagnostic(
            code = CustomCommandDiagnosticCode.READ_FAILED,
            severity = CustomCommandDiagnosticSeverity.WARNING,
            message = "Failed to read custom command: $path " +
                "(${error.message ?: error.javaClass.simpleName})",
            path = path,
        )
}
