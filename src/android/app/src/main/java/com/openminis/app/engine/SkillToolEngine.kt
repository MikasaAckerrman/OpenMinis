package com.openminis.app.engine

import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

data class SkillToolRequest(
    val skill: String,
    val args: String? = null,
)

data class SkillToolResult(
    val success: Boolean,
    val output: String,
    val errorCode: Int? = null,
)

/**
 * [P-54] Pure-JVM `Skill` tool contract (progressive disclosure):
 * - input `skill` (current) or `name` (legacy runtime alias), optional `args`;
 * - blank/missing name -> error code 1 `Invalid skill format: ...`;
 * - unknown skill after the port's flush retry -> error code 2
 *   `Unknown skill: <name>` with optional `Did you mean <candidate>?`
 *   (Levenshtein distance <= 2 over display/short names);
 * - output wraps the body in `<skill_content name="...">`, expands
 *   `${CLAUDE_SKILL_DIR}` / `${ZCODE_SKILL_DIR}` to the base directory and
 *   names the base directory for relative paths.
 */
@Suppress("TooManyFunctions")
object SkillToolEngine {
    const val INVALID_FORMAT_CODE = 1
    const val UNKNOWN_SKILL_CODE = 2
    const val LOAD_FAILED_CODE = 3
    const val SUGGESTION_MAX_DISTANCE = 2

    fun validateInput(argsJson: String): SkillToolResult? {
        val message = invalidFormatMessage(argsJson) ?: return null
        return SkillToolResult(success = false, output = message, errorCode = INVALID_FORMAT_CODE)
    }

    @Suppress("ReturnCount")
    fun parseInput(argsJson: String): SkillToolRequest? {
        val json = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return null
        }
        val rawSkill = rawSkillValue(json) as? String
        if (rawSkill == null || rawSkill.trim().isEmpty()) return null
        if (invalidArgs(json)) return null
        val args = json.opt("args") as? String
        return SkillToolRequest(skill = rawSkill, args = args)
    }

    fun invalidFormatMessage(argsJson: String): String? {
        val json = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return "Invalid skill format: $argsJson"
        }
        val rawSkill = rawSkillValue(json)
        val text = when (rawSkill) {
            is String -> rawSkill
            null -> ""
            else -> rawSkill.toString()
        }
        return when {
            rawSkill !is String || rawSkill.trim().isEmpty() -> "Invalid skill format: $text"
            invalidArgs(json) -> "Invalid skill format: args must be a string"
            else -> null
        }
    }

    private fun invalidArgs(json: JSONObject): Boolean {
        if (!json.has("args")) return false
        val raw = json.opt("args")
        return raw != JSONObject.NULL && raw !is String
    }

    private fun rawSkillValue(json: JSONObject): Any? = when {
        json.has("skill") -> json.opt("skill")
        json.has("name") -> json.opt("name")
        else -> null
    }

    @Suppress(
        "TooGenericExceptionCaught",
        "SwallowedException",
        "InstanceOfCheckForException",
        "ReturnCount",
    )
    suspend fun execute(
        argsJson: String,
        port: SkillCatalogPort,
        onLoaded: (SkillMetadata) -> Unit = {},
        maxBytes: Int = SkillCatalogContract.MAX_SKILL_BYTES,
    ): SkillToolResult {
        validateInput(argsJson)?.let { return it }
        val request = parseInput(argsJson)
            ?: return SkillToolResult(
                success = false,
                output = "Invalid skill format: $argsJson",
                errorCode = INVALID_FORMAT_CODE,
            )
        val content = try {
            port.loadSkill(request.skill, maxBytes)
        } catch (error: SkillNotFoundError) {
            return unknownSkill(request.skill, port.currentCatalog())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            return SkillToolResult(
                success = false,
                output = "Skill load failed: ${error.message ?: error.javaClass.simpleName}",
                errorCode = LOAD_FAILED_CODE,
            )
        }
        onLoaded(content.metadata)
        return SkillToolResult(success = true, output = formatOutput(content))
    }

    fun formatOutput(content: SkillContent): String {
        val body = SkillListing.expandSkillContextVariables(
            content.content,
            content.baseDirectory,
        )
        val lines = listOf(
            "<skill_content name=\"${content.metadata.name}\">",
            "# Skill: ${content.metadata.name}",
            "",
            body,
            "",
            "Base directory for this skill: ${content.baseDirectory}",
            "Relative paths in this skill are relative to this base directory.",
            if (content.truncated) "[Skill content truncated]" else "",
            "</skill_content>",
        ).filter { it.isNotEmpty() }
        return lines.joinToString("\n")
    }

    fun levenshteinDistance(left: String, right: String): Int = when {
        left == right -> 0
        left.isEmpty() -> right.length
        right.isEmpty() -> left.length
        else -> {
            var previous = IntArray(right.length + 1) { it }
            for (i in 1..left.length) {
                previous = nextDistanceRow(left[i - 1], right, previous, i)
            }
            previous[right.length]
        }
    }

    private fun nextDistanceRow(
        leftChar: Char,
        right: String,
        previous: IntArray,
        row: Int,
    ): IntArray {
        val current = IntArray(right.length + 1)
        current[0] = row
        for (j in 1..right.length) {
            val cost = if (leftChar == right[j - 1]) 0 else 1
            current[j] = minOf(
                previous[j] + 1,
                current[j - 1] + 1,
                previous[j - 1] + cost,
            )
        }
        return current
    }

    private fun unknownSkill(requested: String, outcome: SkillLoadOutcome): SkillToolResult {
        val candidates = SkillCatalogMatcher.suggestionCandidates(outcome.skills)
        var best: String? = null
        var bestDistance = SUGGESTION_MAX_DISTANCE + 1
        for (candidate in candidates) {
            val eligible = candidate != requested &&
                abs(candidate.length - requested.length) <= SUGGESTION_MAX_DISTANCE
            if (!eligible) continue
            val distance = levenshteinDistance(requested, candidate)
            if (distance < bestDistance) {
                bestDistance = distance
                best = candidate
            }
        }
        val message = if (best != null) {
            "Unknown skill: $requested. Did you mean $best?"
        } else {
            "Unknown skill: $requested"
        }
        return SkillToolResult(
            success = false,
            output = message,
            errorCode = UNKNOWN_SKILL_CODE,
        )
    }
}
