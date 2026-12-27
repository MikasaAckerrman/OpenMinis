package com.openminis.app.engine

import java.io.File
import java.util.Locale

/**
 * [P-53] Strict-enough Markdown command parser matching the ZCode contract:
 * flat `---` frontmatter (six safe keys, unknown keys warn), description from
 * frontmatter or the first body line, relative-path names, validation.
 */
@Suppress("TooManyFunctions")
internal object CustomCommandParser {
    private val LINE_BREAK = Regex("\\r?\\n")
    private val HEADING_PREFIX = Regex("^#+\\s*")
    private val BULLET_PREFIX = Regex("^[-*]\\s*")
    private const val MAX_DESCRIPTION_LENGTH = CustomCommandContract.MAX_DESCRIPTION_LENGTH

    data class ParsedFrontmatter(
        val keys: List<String>,
        val values: Map<String, String>,
    )

    fun parseMetadata(
        file: File,
        root: CustomCommandRoot,
        rawContent: String,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): CustomCommandMetadata? {
        val path = file.absoluteFile.toPath().normalize().toString()
        val relative = CustomCommandNaming.relativePath(File(root.path), file)
        val name = CustomCommandNaming.fromRelativePath(relative)
        return if (!CustomCommandNaming.isValid(name)) {
            diagnostics.add(
                CustomCommandDiagnostic(
                    code = CustomCommandDiagnosticCode.INVALID_NAME,
                    severity = CustomCommandDiagnosticSeverity.ERROR,
                    message = "Invalid custom command name: $name",
                    path = path,
                    commandName = name,
                ),
            )
            null
        } else {
            parseValidMetadata(root, name, path, rawContent, diagnostics)
        }
    }

    private fun parseValidMetadata(
        root: CustomCommandRoot,
        name: String,
        path: String,
        rawContent: String,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): CustomCommandMetadata? {
        val parsed = parseFrontmatter(rawContent, path, diagnostics)
        val body = stripFrontmatter(rawContent).trim()
        val description = parseScalar(parsed.values["description"]) ?: extractDescription(body)
        return if (description.isNullOrEmpty()) {
            diagnostics.add(
                CustomCommandDiagnostic(
                    code = CustomCommandDiagnosticCode.INVALID_FRONTMATTER,
                    severity = CustomCommandDiagnosticSeverity.ERROR,
                    message = "Custom command must include a description or non-empty body: $path",
                    path = path,
                    commandName = name,
                ),
            )
            null
        } else {
            addUnknownKeyDiagnostics(parsed.keys, name, path, diagnostics)
            CustomCommandMetadata(
                name = name,
                description = truncate(description, MAX_DESCRIPTION_LENGTH),
                allowedTools = parseList(parsed.values["allowed-tools"]),
                argumentHint = parseScalar(parsed.values["argument-hint"]),
                disableNonInteractive = parseBoolean(parsed.values["disable-noninteractive"]),
                model = parseScalar(parsed.values["model"]),
                skills = parseList(parsed.values["skills"]),
                frontmatterKeys = parsed.keys.toList(),
                path = path,
                rootPath = root.path,
                scope = root.scope,
                source = root.source,
            )
        }
    }

    private fun parseFrontmatter(
        rawContent: String,
        path: String,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): ParsedFrontmatter {
        val frontmatter = extractFrontmatter(rawContent)
            ?: return ParsedFrontmatter(emptyList(), emptyMap())
        return parseFlatYaml(frontmatter, path, diagnostics)
    }

    private fun addUnknownKeyDiagnostics(
        keys: List<String>,
        name: String,
        path: String,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ) {
        for (key in keys) {
            if (key !in CustomCommandContract.SAFE_FRONTMATTER_KEYS) {
                diagnostics.add(
                    CustomCommandDiagnostic(
                        code = CustomCommandDiagnosticCode.UNKNOWN_FRONTMATTER,
                        severity = CustomCommandDiagnosticSeverity.WARNING,
                        message = "Unknown custom command frontmatter key: $key",
                        path = path,
                        commandName = name,
                    ),
                )
            }
        }
    }

    fun extractFrontmatter(content: String): String? {
        val normalized = content.removePrefix("\uFEFF")
        val lines = normalized.split(LINE_BREAK)
        val endIndex = frontmatterEnd(lines)
        return if (!isFrontmatterStart(normalized, lines) || endIndex <= 0) {
            null
        } else {
            lines.subList(1, endIndex).joinToString("\n")
        }
    }

    fun stripFrontmatter(content: String): String {
        val normalized = content.removePrefix("\uFEFF")
        val lines = normalized.split(LINE_BREAK)
        val endIndex = frontmatterEnd(lines)
        return if (!normalized.startsWith("---") || endIndex <= 0) {
            content
        } else {
            lines.subList(endIndex + 1, lines.size).joinToString("\n")
        }
    }

    private fun isFrontmatterStart(normalized: String, lines: List<String>): Boolean =
        normalized.startsWith("---") && lines.firstOrNull()?.trim() == "---"

    private fun frontmatterEnd(lines: List<String>): Int =
        lines.withIndex().indexOfFirst { (index, line) ->
            index > 0 && line.trim() == "---"
        }

    private fun parseFlatYaml(
        frontmatter: String,
        path: String,
        diagnostics: MutableList<CustomCommandDiagnostic>,
    ): ParsedFrontmatter {
        val values = LinkedHashMap<String, String>()
        val keys = ArrayList<String>()
        val fileName = File(path).name
        for ((index, line) in frontmatter.split(LINE_BREAK).withIndex()) {
            val trimmed = line.trim()
            val skippable = trimmed.isEmpty() ||
                trimmed.startsWith("#") ||
                line.firstOrNull()?.isWhitespace() == true
            if (!skippable) {
                val separator = line.indexOf(':')
                if (separator <= 0) {
                    diagnostics.add(
                        CustomCommandDiagnostic(
                            code = CustomCommandDiagnosticCode.INVALID_FRONTMATTER,
                            severity = CustomCommandDiagnosticSeverity.WARNING,
                            message = "Invalid frontmatter line ${index + 1} in $fileName",
                            path = path,
                        ),
                    )
                } else {
                    val key = line.substring(0, separator).trim()
                    keys.add(key)
                    values[key] = line.substring(separator + 1).trim()
                }
            }
        }
        return ParsedFrontmatter(keys, values)
    }

    fun parseScalar(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> null
            hasMatchingQuotes(trimmed) -> trimmed.substring(1, trimmed.length - 1).trim()
            else -> trimmed
        }
    }

    private fun hasMatchingQuotes(text: String): Boolean {
        if (text.length < 2) return false
        val first = text.first()
        val last = text.last()
        val doubleQuoted = first == '"' && last == '"'
        val singleQuoted = first == '\'' && last == '\''
        return doubleQuoted || singleQuoted
    }

    fun parseList(value: String?): List<String> {
        val scalar = parseScalar(value) ?: return emptyList()
        val withoutBrackets = scalar.removePrefix("[").removeSuffix("]")
        return withoutBrackets.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun parseBoolean(value: String?): Boolean {
        val scalar = parseScalar(value)?.lowercase(Locale.ROOT)
        return scalar == "true" || scalar == "yes"
    }

    private fun extractDescription(body: String): String? {
        val line = body.split(LINE_BREAK)
            .map { candidate ->
                candidate
                    .replace(HEADING_PREFIX, "")
                    .replace(BULLET_PREFIX, "")
                    .trim()
            }
            .firstOrNull { it.isNotEmpty() }
        return line?.let { truncate(it, MAX_DESCRIPTION_LENGTH) }
    }

    private fun truncate(value: String, maxLength: Int): String =
        if (value.length > maxLength) value.substring(0, maxLength) else value
}
