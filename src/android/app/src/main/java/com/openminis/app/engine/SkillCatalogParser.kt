package com.openminis.app.engine

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/** [P-54] SKILL.md frontmatter parser and capped body reader. */
@Suppress("TooManyFunctions")
object SkillCatalogParser {
    private const val HIGH_SURROGATE_MIN = '\uD800'
    private const val HIGH_SURROGATE_MAX = '\uDBFF'
    private const val BOM = '\uFEFF'

    fun parseMetadata(
        file: File,
        root: SkillRoot,
        rawContent: String,
        diagnostics: MutableList<SkillDiagnostic>,
    ): SkillMetadata? {
        val hostPath = file.toPath().toAbsolutePath().normalize().toString()
        val hostDirectory = file.absoluteFile.parentFile?.toPath()?.normalize()?.toString()
            ?: hostPath
        val context = ParseContext(
            hostPath = hostPath,
            hostDirectory = hostDirectory,
            root = root,
            paths = ModelPaths.of(root, file, hostDirectory),
        )
        val frontmatter = extractFrontmatter(rawContent)
        return if (frontmatter == null) {
            buildMetadata(
                fields = ParsedFields(
                    name = File(hostDirectory).name,
                    description = "",
                    whenToUse = null,
                    frontmatterKeys = emptyList(),
                    safeToAutoLoad = true,
                ),
                context = context,
            )
        } else {
            parseWithFrontmatter(frontmatter, context, diagnostics)
        }
    }

    private fun parseWithFrontmatter(
        frontmatter: String,
        context: ParseContext,
        diagnostics: MutableList<SkillDiagnostic>,
    ): SkillMetadata? {
        val parsed = parseFlatYaml(frontmatter, context.hostPath, diagnostics)
        val fields = resolveFields(parsed, context.hostPath, diagnostics) ?: return null
        return buildMetadata(fields, context)
    }

    private fun resolveFields(
        parsed: FlatYaml,
        hostPath: String,
        diagnostics: MutableList<SkillDiagnostic>,
    ): ParsedFields? {
        val name = parseScalar(parsed.values["name"])
        val rawDescription = parseScalar(parsed.values["description"])
        if (name.isNullOrBlank() || rawDescription.isNullOrBlank()) {
            if (name.isNullOrBlank()) {
                diagnostics.add(
                    error(
                        SkillDiagnosticCode.SKILL_MISSING_NAME,
                        "Skill frontmatter must include a name: $hostPath",
                        hostPath,
                        null,
                    ),
                )
            } else {
                diagnostics.add(
                    error(
                        SkillDiagnosticCode.SKILL_MISSING_DESCRIPTION,
                        "Skill frontmatter must include a description: $hostPath",
                        hostPath,
                        name,
                    ),
                )
            }
            return null
        }
        val description = truncateDescription(rawDescription)
        if (description != rawDescription) {
            diagnostics.add(
                SkillDiagnostic(
                    code = SkillDiagnosticCode.SKILL_DESCRIPTION_TOO_LONG,
                    severity = SkillDiagnosticSeverity.WARNING,
                    message = "Skill description exceeds " +
                        "${SkillCatalogContract.MAX_DESCRIPTION_LENGTH} characters and was " +
                        "truncated: $name",
                    path = hostPath,
                    skillName = name,
                ),
            )
        }
        return ParsedFields(
            name = name,
            description = description,
            whenToUse = parseScalar(parsed.values["when_to_use"]),
            frontmatterKeys = parsed.keys,
            safeToAutoLoad = parsed.keys.all { it in SkillCatalogContract.SAFE_FRONTMATTER_KEYS },
        )
    }

    @Suppress("LoopWithTooManyJumpStatements")
    fun parseFlatYaml(
        frontmatter: String,
        path: String,
        diagnostics: MutableList<SkillDiagnostic>,
    ): FlatYaml {
        val values = LinkedHashMap<String, String>()
        val keys = ArrayList<String>()
        val lines = normalizeNewlines(frontmatter).split('\n')
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank() || line.trimStart().startsWith("#") || line.first().isWhitespace()) {
                index++
                continue
            }
            val separator = line.indexOf(':')
            if (separator <= 0) {
                diagnostics.add(
                    SkillDiagnostic(
                        code = SkillDiagnosticCode.SKILL_INVALID_FRONTMATTER,
                        severity = SkillDiagnosticSeverity.WARNING,
                        message = "Invalid frontmatter line ${index + 1} in " +
                            File(path).name,
                        path = path,
                    ),
                )
                index++
                continue
            }
            val key = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            keys.add(key)
            val style = blockScalarStyle(value)
            if (style != null) {
                val block = readBlockScalar(lines, index + 1, style)
                values[key] = block.value
                index = block.nextIndex
            } else {
                values[key] = value
                index++
            }
        }
        return FlatYaml(values = values, keys = keys)
    }

    fun extractFrontmatter(content: String): String? {
        val normalized = content.removePrefix(BOM.toString())
        val lines = normalizeNewlines(normalized).split('\n')
        val endIndex = if (normalized.startsWith("---") && lines.firstOrNull()?.trim() == "---") {
            lines.withIndex().indexOfFirst { (index, line) ->
                index > 0 && line.trim() == "---"
            }
        } else {
            -1
        }
        if (endIndex <= 0) return null
        val frontmatter = lines.subList(1, endIndex).joinToString("\n")
        // ZCode treats empty frontmatter (`---\n---`) as absent (directory-name skill).
        return frontmatter.takeIf { it.isNotEmpty() }
    }

    fun stripFrontmatter(content: String): String {
        val normalized = content.removePrefix(BOM.toString())
        val lines = normalizeNewlines(normalized).split('\n')
        val endIndex = if (normalized.startsWith("---")) {
            lines.withIndex().indexOfFirst { (index, line) ->
                index > 0 && line.trim() == "---"
            }
        } else {
            -1
        }
        return if (endIndex > 0) {
            lines.subList(endIndex + 1, lines.size).joinToString("\n")
        } else {
            content
        }
    }

    @Suppress("ReturnCount")
    fun readContent(
        metadata: SkillMetadata,
        maxBytes: Int = SkillCatalogContract.MAX_SKILL_BYTES,
    ): SkillContent? {
        val file = File(metadata.hostPath)
        if (!isWithinBoundary(file, metadata.boundaryPath)) return null
        val cap = maxBytes.coerceAtLeast(0)
        val sizeBytes = file.length()
        val truncated = sizeBytes > cap
        val bytes = try {
            if (truncated) readPrefix(file, cap) else file.readBytes()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return null
        val content = stripFrontmatter(String(bytes, StandardCharsets.UTF_8)).trim()
        return SkillContent(
            metadata = metadata,
            content = content,
            baseDirectory = metadata.directory,
            bytesRead = bytes.size,
            sizeBytes = sizeBytes,
            truncated = truncated,
        )
    }

    fun readPrefix(file: File, maxBytes: Int): ByteArray {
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

    fun truncateDescription(value: String): String {
        val maxLength = SkillCatalogContract.MAX_DESCRIPTION_LENGTH
        if (value.length <= maxLength) return value
        var end = maxLength
        if (end > 0 && value[end - 1] in HIGH_SURROGATE_MIN..HIGH_SURROGATE_MAX) end -= 1
        return value.substring(0, end)
    }

    private fun isWithinBoundary(file: File, boundaryPath: String?): Boolean {
        if (boundaryPath == null) return true
        val boundary = try {
            File(boundaryPath).canonicalFile.toPath()
        } catch (_: IOException) {
            File(boundaryPath).toPath().toAbsolutePath().normalize()
        } catch (_: SecurityException) {
            File(boundaryPath).toPath().toAbsolutePath().normalize()
        }
        val canonical = try {
            file.canonicalFile.toPath()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        return canonical != null && (canonical == boundary || canonical.startsWith(boundary))
    }

    private fun buildMetadata(
        fields: ParsedFields,
        context: ParseContext,
    ): SkillMetadata {
        val root = context.root
        val id = File(context.hostDirectory).name
        val qualified = root.namespace?.let { "$it/${fields.name}" }
        return SkillMetadata(
            name = fields.name,
            id = id,
            description = fields.description,
            whenToUse = fields.whenToUse,
            qualifiedName = qualified,
            path = context.paths.filePath,
            directory = context.paths.directory,
            rootPath = context.paths.rootPath,
            hostPath = context.hostPath,
            hostDirectory = context.hostDirectory,
            scope = root.scope,
            source = root.source,
            safeToAutoLoad = fields.safeToAutoLoad,
            frontmatterKeys = fields.frontmatterKeys,
            allowImplicitInvocation = true,
            boundaryPath = root.boundaryPath,
        )
    }

    private fun blockScalarStyle(value: String): BlockStyle? = when {
        value.matches(Regex("^>[+-]?$")) -> BlockStyle.FOLDED
        value.matches(Regex("^\\|[+-]?$")) -> BlockStyle.LITERAL
        else -> null
    }

    private fun readBlockScalar(
        lines: List<String>,
        startIndex: Int,
        style: BlockStyle,
    ): BlockScalar {
        val rawLines = ArrayList<String>()
        var index = startIndex
        while (index < lines.size) {
            val line = lines[index]
            if (line.isNotBlank() && !line.first().isWhitespace()) break
            rawLines.add(line)
            index++
        }
        val indent = rawLines.filter { it.isNotBlank() }
            .minOfOrNull { line -> line.takeWhile { it.isWhitespace() }.length }
        val content = rawLines.map { line ->
            if (line.isBlank()) "" else line.drop(indent ?: 0)
        }
        val value = if (style == BlockStyle.FOLDED) {
            foldLines(content)
        } else {
            content.joinToString("\n").trim()
        }
        return BlockScalar(value = value, nextIndex = index)
    }

    private fun foldLines(lines: List<String>): String {
        val paragraphs = ArrayList<String>()
        val current = ArrayList<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (current.isNotEmpty()) {
                    paragraphs.add(current.joinToString(" "))
                    current.clear()
                }
            } else {
                current.add(trimmed)
            }
        }
        if (current.isNotEmpty()) paragraphs.add(current.joinToString(" "))
        return paragraphs.joinToString("\n").trim()
    }

    private fun parseScalar(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> null
            isQuoted(trimmed) -> trimmed.substring(1, trimmed.length - 1).trim()
            else -> trimmed
        }
    }

    private fun isQuoted(value: String): Boolean {
        val first = value.firstOrNull() ?: return false
        return value.length >= 2 && first == value.last() &&
            (first == '"' || first == '\'')
    }

    private fun normalizeNewlines(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n')

    private fun error(
        code: SkillDiagnosticCode,
        message: String,
        path: String,
        skillName: String?,
    ): SkillDiagnostic = SkillDiagnostic(
        code = code,
        severity = SkillDiagnosticSeverity.ERROR,
        message = message,
        path = path,
        skillName = skillName,
    )

    data class FlatYaml(val values: Map<String, String>, val keys: List<String>)

    private data class ParsedFields(
        val name: String,
        val description: String,
        val whenToUse: String?,
        val frontmatterKeys: List<String>,
        val safeToAutoLoad: Boolean,
    )

    private data class ParseContext(
        val hostPath: String,
        val hostDirectory: String,
        val root: SkillRoot,
        val paths: ModelPaths,
    )

    private enum class BlockStyle { FOLDED, LITERAL }

    private data class BlockScalar(val value: String, val nextIndex: Int)

    private data class ModelPaths(
        val filePath: String,
        val directory: String,
        val rootPath: String,
    ) {
        companion object {
            fun of(root: SkillRoot, file: File, hostDirectory: String): ModelPaths {
                val hostRoot = File(root.path).toPath().toAbsolutePath().normalize()
                val hostFile = file.toPath().toAbsolutePath().normalize()
                val relativeDir = try {
                    hostRoot.relativize(hostFile.parent ?: hostRoot)
                        .toString()
                        .replace(File.separatorChar, '/')
                } catch (_: IllegalArgumentException) {
                    ""
                }
                val guestRoot = root.guestPath?.trimEnd('/')
                if (guestRoot != null) {
                    val guestDir = if (relativeDir.isEmpty() || relativeDir == ".") {
                        guestRoot
                    } else {
                        "$guestRoot/$relativeDir"
                    }
                    return ModelPaths(
                        filePath = "$guestDir/${SkillCatalogContract.SKILL_FILE_NAME}",
                        directory = guestDir,
                        rootPath = guestRoot,
                    )
                }
                val dir = hostDirectory.replace(File.separatorChar, '/')
                return ModelPaths(
                    filePath = "$dir/${SkillCatalogContract.SKILL_FILE_NAME}",
                    directory = dir,
                    rootPath = root.path.replace(File.separatorChar, '/'),
                )
            }
        }
    }
}
