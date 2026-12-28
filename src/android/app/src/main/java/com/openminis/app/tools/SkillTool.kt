package com.openminis.app.tools

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.engine.EngineTool
import com.openminis.app.engine.MutationKind
import com.openminis.app.engine.PlanModePolicy
import com.openminis.app.engine.RiskLevel
import com.openminis.app.engine.SkillCatalogContract
import com.openminis.app.engine.SkillCatalogPort
import com.openminis.app.engine.SkillMetadata
import com.openminis.app.engine.SkillToolEngine
import com.openminis.app.engine.ToolCapabilities
import com.openminis.app.engine.ToolContext
import com.openminis.app.engine.ToolErrorCode
import com.openminis.app.engine.ToolScheduler
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [P-54] `Skill` tool surface (backend; UI/ChatViewModel wiring parked):
 * read-only, low-risk, no approval, progressive disclosure via
 * [SkillCatalogPort]. The registry is not changed until the UI handoff
 * registers [EngineToolAdapter] (existing 34-tool surface stays byte-identical).
 */
object SkillTool {
    const val NAME = SkillCatalogContract.SKILL_TOOL_NAME
    const val TIMEOUT_MS = 30_000L

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Invoke a skill.\n\n" +
            "A skill is a packaged set of instructions the user or project has set up " +
            "for a particular kind of task (deploy steps, a review checklist, a " +
            "repo-specific workflow). Available skills appear in a system-reminder " +
            "listing with one-line descriptions. When the task at hand is one a listed " +
            "skill covers, call this tool first — the skill's instructions load into the " +
            "turn for you to follow in place of your default approach. Users may also " +
            "ask for one by name (`/<name>`, or \"slash command\"); that's a request to " +
            "invoke it.\n\n" +
            "- `skill`: exact name from the listing, no leading slash.\n" +
            "- `args`: optional arguments to pass through.\n\n" +
            "Only names from the listing (or that the user typed explicitly) are valid. " +
            "If the skill content is already loaded this turn, follow it directly rather " +
            "than calling again.",
        parameters = mapOf(
            "skill" to AgentToolParam(
                type = "string",
                description = "The name of a skill from the available-skills list. " +
                    "Do not guess names.",
            ),
            "args" to AgentToolParam(
                type = "string",
                description = "Optional arguments for the skill",
            ),
        ),
        required = listOf("skill"),
        propertyOrdering = listOf("skill", "args"),
    )

    /** ToolCapabilities metadata used once the UI handoff registers the tool. */
    fun capabilities(): ToolCapabilities = ToolCapabilities(
        name = NAME,
        mutation = MutationKind.READ,
        readOnly = true,
        destructive = false,
        needsApproval = false,
        alwaysAsk = false,
        risk = RiskLevel.LOW,
        effect = ToolScheduler.Effect.READ,
        io = true,
        planPolicy = PlanModePolicy.ALLOW,
        categoryKey = "system",
        argAliases = mapOf("name" to "skill"),
    )

    suspend fun execute(
        argsJson: String,
        port: SkillCatalogPort,
        onLoaded: (SkillMetadata) -> Unit = {},
        sessionId: String = "",
        timeoutMs: Long = TIMEOUT_MS,
    ): ToolExecutionResult {
        val toolTitle = if (sessionId.isEmpty()) "Skill" else "Load skill"
        val result = withTimeoutOrNull(timeoutMs) {
            SkillToolEngine.execute(argsJson, port, onLoaded)
        }
        if (result == null) {
            return ToolExecutionResult(
                "Skill loading timed out",
                false,
                toolTitle = toolTitle,
                timedOut = true,
                errorCode = ToolErrorCode.TIMEOUT,
            )
        }
        return if (result.success) {
            ToolExecutionResult(result.output, true, toolTitle = toolTitle)
        } else {
            ToolExecutionResult(
                result.output,
                false,
                toolTitle = toolTitle,
                errorCode = when (result.errorCode) {
                    SkillToolEngine.INVALID_FORMAT_CODE -> ToolErrorCode.INVALID_ARGUMENTS
                    else -> ToolErrorCode.EXECUTION_FAILED
                },
            )
        }
    }

    /** Engine adapter ready for `ToolRegistry.register` at the UI handoff. */
    class EngineToolAdapter(
        private val port: SkillCatalogPort,
        private val onLoaded: (SkillMetadata) -> Unit = {},
    ) : EngineTool {
        override val name: String = NAME
        override val mutation: MutationKind = MutationKind.READ
        override val capabilities: ToolCapabilities get() = SkillTool.capabilities()

        override fun definition(): AgentToolDefinition = SkillTool.definition()

        override suspend fun execute(argsJson: String, ctx: ToolContext): ToolExecutionResult =
            SkillTool.execute(argsJson, port, onLoaded, ctx.sessionId)
    }
}
