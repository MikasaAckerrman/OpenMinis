package com.openminis.app.service

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.data.DraftStore
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.ui.chat.ChatViewModelStore

/**
 * [T-session-purge] Everything that belongs to one session, outside the
 * database.
 *
 * Deleting a session removed its row from the database - and left every
 * other trace of it behind:
 *
 *   - the composer draft,
 *   - the last-sent recovery text,
 *   - the queued prompt,
 *   - the text the composer held before a queued message was edited,
 *   - the edit marks for that session's messages,
 *   - the offload permissions the user granted or denied for it,
 *   - the skill and MCP overrides chosen for it,
 *   - the media folder,
 *   - [W3-plan-state] the todo checklist and the approved plan.
 *
 * The cleanup functions for most of these already existed. None of them was
 * ever called from the delete path, so they accumulated for as long as the
 * app was installed - and they are the user's own words.
 *
 * Every path that deletes a session must call [purge]. The database delete
 * and the purge belong together: one removes the conversation, the other
 * removes what the app still remembers about it.
 */
object SessionPurge {

    /**
     * Remove every trace of [sessionId] that is not in the database.
     *
     * Safe to call for a session that does not exist, and safe to call twice.
     * Each step is independent: one failing store must not stop the others
     * from being cleaned, because the point of the call is to leave nothing
     * behind.
     */
    fun purge(context: Context, sessionId: String) {
        if (sessionId.isEmpty()) return

        // In-memory state. These are cheap and cannot fail.
        runCatching { ChatViewModelStore.release(sessionId) }
        runCatching { SessionBadgeStore.clear(sessionId) }
        runCatching { MessageEditStore.clearSession(sessionId) }
        runCatching { OffloadPermissionManager.clearSessionGrants(sessionId) }
        // [W3-plan-state] The checklist and the approved plan are durable
        // session state now — one delete must take both the memory copy and
        // the persisted entry, or the next session with the same id inherits
        // a stranger's plan.
        runCatching { com.openminis.app.engine.TodoStore.shared.clear(sessionId) }
        // [P-48] MCP live descriptor baselines and catalog cache are
        // per-session; a deleted session must not leave them behind until
        // TTL/LRU eviction.
        bestEffort { com.openminis.app.engine.McpLiveRecheck.clearSession(sessionId) }
        bestEffort { com.openminis.app.engine.McpToolCatalogCache.DEFAULT.clearSession(sessionId) }
        // [P-52] SessionStart fires once per session per runtime; a deleted
        // session id must start fresh if it is ever reused.
        bestEffort { com.openminis.app.tools.ToolHooks.forgetSession(sessionId) }
        // [W2-15] Drop the session's canonical-base cache entry so the map
        // does not grow with every deleted session.
        runCatching { com.openminis.app.sandbox.PRootKernel.forgetSession(sessionId) }

        // Durable per-session text: draft, last-sent, queue, pre-edit backup.
        runCatching { DraftStore.clearSession(context, sessionId) }

        // Per-session overrides the user chose for this conversation, and
        // the media the conversation produced.
        val app = context.applicationContext as? MinisApp
        runCatching { app?.skillRepository?.clearSessionOverrides(sessionId) }
        runCatching { app?.mcpRepository?.clearSessionOverrides(sessionId) }
        runCatching { com.openminis.app.data.storage.MediaStore(context).deleteSessionMedia(sessionId) }
    }

    /** Run one cleanup step; a failure is logged and never aborts the purge. */
    @Suppress("TooGenericExceptionCaught")
    private fun bestEffort(step: () -> Unit) {
        try {
            step()
        } catch (e: Exception) {
            com.openminis.app.logging.AppLogger.warning(
                "SessionPurge",
                "cleanup failed: ${e.message}",
            )
        }
    }

    /**
     * [T-session-purge] Drop the leftovers of sessions that no longer exist.
     *
     * The delete path is not the only way a session can disappear, and a
     * store that has been leaking for months still holds the old keys. The
     * live session ids are the ones the database still knows about; every
     * key belonging to anything else is removed.
     *
     * Cheap enough to run when the session list loads - it touches only the
     * preferences file, not the database.
     */
    fun sweepOrphans(context: Context, liveSessionIds: Set<String>) {
        if (liveSessionIds.isEmpty()) return
        runCatching { DraftStore.removeOrphans(context, liveSessionIds) }
        // [W3-plan-state] Same leak profile as the drafts: durable plan state
        // outlives a session row it belongs to unless something sweeps it.
        runCatching { com.openminis.app.data.SessionPlanStore.removeOrphans(context, liveSessionIds) }
    }
}
