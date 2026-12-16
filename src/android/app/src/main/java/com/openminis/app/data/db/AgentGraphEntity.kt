package com.openminis.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.json.Json
import com.openminis.app.data.model.AgentGraph

/**
 * Room entity for AgentGraph. Stored as JSON blob for schema flexibility.
 *
 * [P-04] The two indices are the ones MIGRATION_3_4 has always created on
 * `agent_graphs`; declaring them here makes the entity's exported schema match
 * the real post-migration database (migration tests v3->v6).
 */
@Entity(
    tableName = "agent_graphs",
    indices = [
        Index(name = "idx_agent_graphs_name", value = ["name"]),
        Index(
            name = "idx_agent_graphs_updated",
            value = ["updated_at"],
            orders = [Index.Order.DESC],
        ),
    ],
)
data class AgentGraphEntity(
    @PrimaryKey val id: String,
    val name: String,
    val version: Int,
    @ColumnInfo(name = "json_config") val jsonConfig: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toDomain(): AgentGraph {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        return json.decodeFromString(jsonConfig)
    }

    companion object {
        fun fromDomain(graph: AgentGraph): AgentGraphEntity {
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
            return AgentGraphEntity(
                id = graph.id,
                name = graph.name,
                version = graph.version,
                jsonConfig = json.encodeToString(AgentGraph.serializer(), graph),
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
            )
        }
    }
}