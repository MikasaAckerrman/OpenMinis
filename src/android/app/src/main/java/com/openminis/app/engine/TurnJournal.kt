@file:Suppress("SwallowedException")

package com.openminis.app.engine

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** [P-27] Lifecycle of one journaled tool intent. */
enum class ToolIntentState { PREPARED, COMPLETED, INTERRUPTED }

/**
 * Durable record of one tool call. [PREPARED] is written and fsynced BEFORE
 * a side-effect tool executes; a crash between the side effect and the result
 * record therefore leaves a PREPARED intent, which recovery turns into an
 * explicit interrupted result instead of repeating a non-idempotent call.
 */
data class ToolIntentRecord(
    val callId: String,
    val toolName: String,
    val argsJson: String,
    val blockIndex: Int,
    val sideEffect: Boolean,
    val state: ToolIntentState = ToolIntentState.PREPARED,
    val success: Boolean? = null,
    val output: String? = null,
    val errorCode: ToolErrorCode? = null,
    val artifactPath: String? = null,
)

/** [P-27] Persisted assistant round: text + tool calls with their blockIndex. */
data class AssistantRoundRecord(
    val round: Int,
    val text: String,
    val reasoning: String?,
    val calls: List<EngineToolCall>,
)

/** Snapshot of a journal file after crash or cold resume. */
data class TurnRecovery(
    val snapshot: TurnSnapshot? = null,
    val assistantRound: AssistantRoundRecord? = null,
    val intents: List<ToolIntentRecord> = emptyList(),
) {
    fun intentFor(callId: String): ToolIntentRecord? =
        intents.firstOrNull { it.callId == callId }

    /** Persisted calls restored in their original block order. */
    fun callsInBlockOrder(): List<EngineToolCall> =
        assistantRound?.calls?.sortedBy { it.blockIndex }.orEmpty()
}

/**
 * [P-27] Durable turn journal seam. The production implementation is
 * [FileTurnJournal] (append-only JSONL + fsync); tests inject wrappers to
 * simulate a process crash between the side effect and the result record.
 */
interface TurnJournal {
    fun saveSnapshot(snapshot: TurnSnapshot)
    fun recordAssistantRound(turnId: String, record: AssistantRoundRecord)
    fun recordIntent(turnId: String, record: ToolIntentRecord)
    fun recordResult(turnId: String, record: ToolIntentRecord)
    fun read(turnId: String): TurnRecovery
    fun clear(turnId: String)

    fun loadSnapshot(turnId: String): TurnSnapshot? = read(turnId).snapshot

    companion object {
        /** No-op journal: headless/test callers without persistence. */
        val NONE: TurnJournal = NoOpTurnJournal()
    }
}

private class NoOpTurnJournal : TurnJournal {
    override fun saveSnapshot(snapshot: TurnSnapshot) = Unit
    override fun recordAssistantRound(turnId: String, record: AssistantRoundRecord) = Unit
    override fun recordIntent(turnId: String, record: ToolIntentRecord) = Unit
    override fun recordResult(turnId: String, record: ToolIntentRecord) = Unit
    override fun read(turnId: String): TurnRecovery = TurnRecovery()
    override fun clear(turnId: String) = Unit
}

/**
 * Append-only durable journal, one JSONL file per turn. Every append is
 * flushed and fsynced, so PREPARED intents survive a process kill before the
 * tool effect starts. A torn final line (no trailing newline) is ignored on
 * read; complete earlier records stay valid.
 */
class FileTurnJournal(private val dir: File) : TurnJournal {

    private val lock = Any()

    override fun saveSnapshot(snapshot: TurnSnapshot) {
        append(
            snapshot.turnId,
            JSONObject().apply {
                put(FIELD_TYPE, TYPE_SNAPSHOT)
                put(FIELD_TURN_ID, snapshot.turnId)
                put(FIELD_SESSION_ID, snapshot.sessionId)
                put(FIELD_PHASE, snapshot.phase.name)
                put(FIELD_ROUND, snapshot.round)
                put(FIELD_UPDATED_AT, snapshot.updatedAtMs)
            },
        )
    }

    override fun recordAssistantRound(turnId: String, record: AssistantRoundRecord) {
        val calls = JSONArray()
        for (call in record.calls) {
            calls.put(
                JSONObject().apply {
                    put(FIELD_CALL_ID, call.id)
                    put(FIELD_TOOL_NAME, call.name)
                    put(FIELD_ARGS_JSON, call.argsJson)
                    put(FIELD_BLOCK_INDEX, call.blockIndex)
                },
            )
        }
        append(
            turnId,
            JSONObject().apply {
                put(FIELD_TYPE, TYPE_ROUND)
                put(FIELD_ROUND, record.round)
                put(FIELD_TEXT, record.text)
                put(FIELD_REASONING, record.reasoning ?: JSONObject.NULL)
                put(FIELD_CALLS, calls)
            },
        )
    }

    override fun recordIntent(turnId: String, record: ToolIntentRecord) {
        append(turnId, encodeIntent(TYPE_INTENT, record))
    }

    override fun recordResult(turnId: String, record: ToolIntentRecord) {
        append(turnId, encodeIntent(TYPE_RESULT, record))
    }

    override fun read(turnId: String): TurnRecovery {
        val content = readFile(fileFor(turnId))
        var snapshot: TurnSnapshot? = null
        var round: AssistantRoundRecord? = null
        val intents = LinkedHashMap<String, ToolIntentRecord>()
        for (line in completeLines(content)) {
            val obj = parseObject(line) ?: continue
            when (obj.optString(FIELD_TYPE)) {
                TYPE_SNAPSHOT -> snapshot = parseSnapshot(obj) ?: snapshot
                TYPE_ROUND -> round = parseRound(obj) ?: round
                TYPE_INTENT, TYPE_RESULT -> parseIntent(obj)?.let { intents[it.callId] = it }
            }
        }
        return TurnRecovery(
            snapshot = snapshot,
            assistantRound = round,
            intents = intents.values.sortedBy { it.blockIndex },
        )
    }

    override fun clear(turnId: String) {
        synchronized(lock) {
            fileFor(turnId).delete()
        }
    }

    private fun append(turnId: String, json: JSONObject) {
        synchronized(lock) {
            dir.mkdirs()
            val file = fileFor(turnId)
            FileOutputStream(file, true).use { out ->
                // [P-28 follow-up] A torn final line left by a crash has no
                // newline; separate it so the new record is never glued onto it.
                val needsSeparator = file.length() > 0 && RandomAccessFile(file, "r").use { raf ->
                    raf.seek(file.length() - 1)
                    raf.read() != '\n'.code
                }
                if (needsSeparator) out.write('\n'.code)
                out.write(json.toString().toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
                out.fd.sync()
            }
        }
    }

    private fun fileFor(turnId: String): File = File(dir, journalFileName(turnId))

    companion object {
        const val FILE_SUFFIX = ".turnjournal"

        fun journalFileName(turnId: String): String =
            sha256Hex(turnId) + FILE_SUFFIX

        private fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

private fun encodeIntent(type: String, record: ToolIntentRecord): JSONObject =
    JSONObject().apply {
        put(FIELD_TYPE, type)
        put(FIELD_CALL_ID, record.callId)
        put(FIELD_TOOL_NAME, record.toolName)
        put(FIELD_ARGS_JSON, record.argsJson)
        put(FIELD_BLOCK_INDEX, record.blockIndex)
        put(FIELD_SIDE_EFFECT, record.sideEffect)
        put(FIELD_STATE, record.state.name)
        put(FIELD_SUCCESS, record.success ?: JSONObject.NULL)
        put(FIELD_OUTPUT, record.output ?: JSONObject.NULL)
        put(FIELD_ERROR_CODE, record.errorCode?.name ?: JSONObject.NULL)
        put(FIELD_ARTIFACT_PATH, record.artifactPath ?: JSONObject.NULL)
    }

/**
 * [P-28 follow-up] Fail-closed read: an I/O error must not look like an empty
 * journal, otherwise recovery could re-execute a side-effect intent.
 */
private fun readFile(file: File): String =
    if (!file.exists()) "" else file.readText()

private fun completeLines(content: String): List<String> {
    if (content.isEmpty()) return emptyList()
    val complete = if (content.endsWith('\n')) content.dropLast(1) else {
        val lastNewline = content.lastIndexOf('\n')
        if (lastNewline < 0) "" else content.substring(0, lastNewline)
    }
    return if (complete.isEmpty()) emptyList() else complete.split('\n')
}

private fun parseObject(line: String): JSONObject? {
    if (line.isEmpty()) return null
    return try {
        JSONObject(line)
    } catch (e: JSONException) {
        null
    }
}

private fun parseSnapshot(obj: JSONObject): TurnSnapshot? {
    val phase = parsePhase(obj.optString(FIELD_PHASE)) ?: return null
    return TurnSnapshot(
        turnId = obj.optString(FIELD_TURN_ID),
        sessionId = obj.optString(FIELD_SESSION_ID),
        phase = phase,
        round = obj.optInt(FIELD_ROUND),
        updatedAtMs = obj.optLong(FIELD_UPDATED_AT),
    )
}

private fun parseRound(obj: JSONObject): AssistantRoundRecord? {
    val arr = obj.optJSONArray(FIELD_CALLS) ?: JSONArray()
    val calls = mutableListOf<EngineToolCall>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        calls.add(
            EngineToolCall(
                id = o.optString(FIELD_CALL_ID),
                name = o.optString(FIELD_TOOL_NAME),
                argsJson = o.optString(FIELD_ARGS_JSON),
                blockIndex = o.optInt(FIELD_BLOCK_INDEX),
            ),
        )
    }
    val reasoning = if (obj.isNull(FIELD_REASONING)) null else obj.optString(FIELD_REASONING)
    return AssistantRoundRecord(
        round = obj.optInt(FIELD_ROUND),
        text = obj.optString(FIELD_TEXT),
        reasoning = reasoning,
        calls = calls,
    )
}

private fun parseIntent(obj: JSONObject): ToolIntentRecord? {
    val state = parseIntentState(obj.optString(FIELD_STATE)) ?: return null
    val success = if (obj.isNull(FIELD_SUCCESS)) null else obj.optBoolean(FIELD_SUCCESS)
    val output = if (obj.isNull(FIELD_OUTPUT)) null else obj.optString(FIELD_OUTPUT)
    val artifactPath = if (obj.isNull(FIELD_ARTIFACT_PATH)) null else obj.optString(FIELD_ARTIFACT_PATH)
    return ToolIntentRecord(
        callId = obj.optString(FIELD_CALL_ID),
        toolName = obj.optString(FIELD_TOOL_NAME),
        argsJson = obj.optString(FIELD_ARGS_JSON),
        blockIndex = obj.optInt(FIELD_BLOCK_INDEX),
        sideEffect = obj.optBoolean(FIELD_SIDE_EFFECT),
        state = state,
        success = success,
        output = output,
        errorCode = parseErrorCode(obj.optString(FIELD_ERROR_CODE)),
        artifactPath = artifactPath,
    )
}

private fun parsePhase(raw: String): TurnPhase? = try {
    TurnPhase.valueOf(raw)
} catch (e: IllegalArgumentException) {
    null
}

private fun parseIntentState(raw: String): ToolIntentState? = try {
    ToolIntentState.valueOf(raw)
} catch (e: IllegalArgumentException) {
    null
}

private fun parseErrorCode(raw: String): ToolErrorCode? {
    if (raw.isEmpty()) return null
    return try {
        ToolErrorCode.valueOf(raw)
    } catch (e: IllegalArgumentException) {
        null
    }
}

private const val TYPE_SNAPSHOT = "snapshot"
private const val TYPE_ROUND = "round"
private const val TYPE_INTENT = "intent"
private const val TYPE_RESULT = "result"
private const val FIELD_TYPE = "type"
private const val FIELD_TURN_ID = "turnId"
private const val FIELD_SESSION_ID = "sessionId"
private const val FIELD_PHASE = "phase"
private const val FIELD_ROUND = "round"
private const val FIELD_UPDATED_AT = "updatedAtMs"
private const val FIELD_CALLS = "calls"
private const val FIELD_CALL_ID = "callId"
private const val FIELD_TOOL_NAME = "toolName"
private const val FIELD_ARGS_JSON = "argsJson"
private const val FIELD_BLOCK_INDEX = "blockIndex"
private const val FIELD_SIDE_EFFECT = "sideEffect"
private const val FIELD_STATE = "state"
private const val FIELD_SUCCESS = "success"
private const val FIELD_OUTPUT = "output"
private const val FIELD_ERROR_CODE = "errorCode"
private const val FIELD_ARTIFACT_PATH = "artifactPath"
private const val FIELD_TEXT = "text"
private const val FIELD_REASONING = "reasoning"
