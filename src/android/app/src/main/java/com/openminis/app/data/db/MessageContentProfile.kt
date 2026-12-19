package com.openminis.app.data.db

import androidx.room.ColumnInfo

/**
 * [P-33 / ZC-PP-024] Read profiles for messages.
 *
 * `FULL` reads the complete `MessageEntity` (parts JSON + reasoning) for the
 * chat transcript. `INDEX` is the lightweight list profile: SQL selects only
 * ordering/metadata columns covered by `index_messages_content_profile`, so
 * neither `parts_json` (tool output blobs) nor `reasoning_content` is touched
 * or materialized for list views. The v17->v18 migration adds that cover index.
 */
enum class MessageContentProfile(
    val wireName: String,
    val includesContent: Boolean,
) {
    FULL("full", true),
    INDEX("index", false),
    ;

    companion object {
        fun fromWire(raw: String?): MessageContentProfile =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() } ?: FULL
    }
}

/**
 * Row projection returned by the `contentProfile="index"` SQL query. Contains
 * no parts/reasoning fields; the covering index serves this projection
 * without reading the table's heavy blob pages.
 */
data class MessageIndexRow(
    val id: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    val role: String,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long?,
)
