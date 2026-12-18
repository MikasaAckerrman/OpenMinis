package com.openminis.app.tools

import com.openminis.app.engine.EngineAgentLoop
import com.openminis.app.engine.ToolErrorCode

/** [P-27] Production mapping from a tool result to the engine outcome. */
fun ToolExecutionResult.toEngineOutcome(): EngineAgentLoop.ToolOutcome =
    EngineAgentLoop.ToolOutcome(
        output = output,
        success = success,
        errorCode = errorCode ?: when {
            timedOut -> ToolErrorCode.TIMEOUT
            !success -> ToolErrorCode.EXECUTION_FAILED
            else -> null
        },
        artifactPath = artifactPath,
        truncated = truncated,
        originalChars = originalChars,
    )
