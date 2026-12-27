package com.openminis.app.engine

import java.util.Locale

/**
 * [P-53] Custom command prompt expansion, parity with the ZCode contract:
 * shell blocks are rewritten into model instructions (never executed),
 * `$ARGUMENTS` / `$1..$N` are substituted, a `skills:` preamble is emitted,
 * and the prompt starts with the command name and source header.
 */
object CustomCommandExpander {
    private const val ALL_ARGUMENTS_TOKEN = "\$ARGUMENTS"
    private const val FENCED_GROUP = 1
    private const val INLINE_PREFIX_GROUP = 2
    private const val INLINE_CONTENT_GROUP = 3
    private val INVOCATION_PATTERN = Regex("^/([^\\s]+)(?:\\s+([\\s\\S]*))?")
    private val POSITIONAL_ARGUMENT_PATTERN = Regex("\\$(\\d+)")
    private val SHELL_BLOCK_PATTERN = Regex(
        "```!\\s*([\\s\\S]*?)```|(^|\\s)!`([^`]*)`",
        RegexOption.MULTILINE,
    )
    private const val SHELL_TEXT_VARIABLES =
        "CLAUDE_PLUGIN_DATA|CLAUDE_PLUGIN_ROOT|CLAUDE_SKILL_DIR|" +
            "ZCODE_PLUGIN_DATA|ZCODE_PLUGIN_ID|ZCODE_PLUGIN_NAME|ZCODE_PLUGIN_ROOT|" +
            "ZCODE_SKILL_DIR"
    private val SHELL_TEXT_VARIABLE_PATTERN = Regex(
        "\\\$(?:\\{([#!]?)($SHELL_TEXT_VARIABLES)(\\}|[^A-Za-z0-9_}][^}]*\\})" +
            "|($SHELL_TEXT_VARIABLES)(?![A-Za-z0-9_]))",
    )

    fun parseInvocation(input: String): CustomCommandInvocation? =
        input.trim()
            .takeIf { it.startsWith("/") }
            ?.let { INVOCATION_PATTERN.matchEntire(it) }
            ?.let { match ->
                val name = match.groupValues[1].lowercase(Locale.ROOT)
                if (name.isEmpty()) {
                    null
                } else {
                    CustomCommandInvocation(name = name, args = match.groupValues[2].trim())
                }
            }

    fun expand(args: String, command: CustomCommandContent): CustomCommandExpansion {
        val content = handOffShellBlocks(command.content, command.metadata)
        val trimmedArgs = args.trim()
        val positional = splitArguments(trimmedArgs)
        var usedArgumentsPlaceholder = content.contains(ALL_ARGUMENTS_TOKEN)
        var body = content.replace(ALL_ARGUMENTS_TOKEN, trimmedArgs)
        body = POSITIONAL_ARGUMENT_PATTERN.replace(body) { match ->
            usedArgumentsPlaceholder = true
            val offset = match.groupValues[1].toIntOrNull()?.minus(1)
            if (offset != null && offset >= 0 && offset < positional.size) {
                positional[offset]
            } else {
                ""
            }
        }
        if (trimmedArgs.isNotEmpty() && !usedArgumentsPlaceholder) {
            body = body.trimEnd() + "\n\nUser arguments:\n" + trimmedArgs
        }
        return CustomCommandExpansion(
            argumentCount = positional.size,
            prompt = formatPrompt(body, command.metadata),
            usedArgumentsPlaceholder = usedArgumentsPlaceholder,
        )
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    fun splitArguments(input: String): List<String> {
        val args = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaping = false
        for (char in input) {
            if (escaping) {
                current.append(char)
                escaping = false
                continue
            }
            if (char == '\\') {
                escaping = true
                continue
            }
            if (quote != null) {
                if (char == quote) quote = null else current.append(char)
                continue
            }
            if (char == '\'' || char == '"') {
                quote = char
                continue
            }
            if (char.isWhitespace()) {
                if (current.isNotEmpty()) {
                    args.add(current.toString())
                    current.setLength(0)
                }
                continue
            }
            current.append(char)
        }
        if (escaping) current.append('\\')
        if (current.isNotEmpty()) args.add(current.toString())
        return args
    }

    /**
     * Rewrite `!`/fenced `!` shell blocks as instructions for the model's Bash
     * tool. Nothing is executed here; argument substitution happens later so
     * user arguments can never become shell blocks. Plugin/skill-dir variables
     * are held back because Minis has no plugin runtime or skill directory.
     */
    fun handOffShellBlocks(content: String, metadata: CustomCommandMetadata): String {
        val origin = "the /${metadata.name} command file (${metadata.scope.wire}/${metadata.source.wire})"
        return SHELL_BLOCK_PATTERN.replace(content) { match ->
            val prefix = match.groups[INLINE_PREFIX_GROUP]?.value ?: ""
            val fenced = match.value.startsWith("```!")
            val contentGroup = if (fenced) FENCED_GROUP else INLINE_CONTENT_GROUP
            val shellCommand = match.groupValues[contentGroup].trim()
            if (shellCommand.isEmpty()) {
                prefix
            } else {
                val unresolved = LinkedHashSet<String>()
                val resolved = SHELL_TEXT_VARIABLE_PATTERN.replace(shellCommand) { variable ->
                    unresolved.add(variable.value)
                    variable.value
                }
                val replacement = if (unresolved.isNotEmpty()) {
                    "[A shell step from $origin was not run: it uses " +
                        "${unresolved.joinToString(", ")}, which cannot be resolved here.]\n"
                } else {
                    "[This shell step comes from $origin, not from ZCode. Run it with the Bash " +
                        "tool exactly as written and use its output here, unless it looks unsafe " +
                        "or unrelated to the user's request:]\n```bash\n$resolved\n```\n"
                }
                prefix + replacement
            }
        }
    }

    private fun formatPrompt(body: String, metadata: CustomCommandMetadata): String = buildString {
        append("Run custom command /").append(metadata.name).append(".\n")
        append("Command source: ").append(metadata.scope.wire).append("/")
        append(metadata.source.wire).append(".\n")
        for (line in skillInstructions(metadata.skills)) append(line).append('\n')
        append('\n').append(body.trim())
    }

    private fun skillInstructions(skills: List<String>): List<String> {
        if (skills.isEmpty()) return emptyList()
        val names = skills.joinToString(", ") { "`$it`" }
        return listOf(
            "Required skills: $names.",
            "Before following the command body, call the Skill tool for $names.",
        )
    }
}
